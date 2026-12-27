package dev.kizuna.meridian.humanoid.fabric;

import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.check;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.run;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.waitUntil;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;

/**
 * 沿路走过的人：看不见的地方现身，从玩家身边走过去不停，走到头没人看见才消失；能叫停、能放行；
 * 路上被墙堵死时不在玩家眼前穿过去，掉头走；一伙人可以一起收进轻场。
 */
public final class HumanoidTravelGameTest {
    private static final int TIMEOUT = 2400;
    private static final int APART = 14_336;
    private static final int LANE = 512;
    private static final int CHUNKS = 6;
    /** 路在玩家北边这么远擦过去。 */
    private static final int ASIDE = 6;
    private static final int HALF = 72;
    private static final double JUMP = 2.5;
    /** 两倍快的人一刻最多走这么远。 */
    private static final double PACE = 0.7;
    /** 每刻挪不到这么多格算没在走（动画库也按这个判）；半路最多空这么几刻。 */
    private static final double STILL = 0.02;
    private static final int HITCH = 2;
    private static final int WARM_UP = 40;

    /** 一条东西向的直路、一名站在路边的玩家。 */
    private record Lane(GameTestHelper context, CrisisTestPlayer fixture, List<BlockPos> road, List<long[]> forced) {
        static Lane open(GameTestHelper context, int lane) {
            CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
            ServerPlayer player = fixture.player();
            ServerLevel level = context.getLevel();
            BlockPos column = context.absolutePos(BlockPos.ZERO).offset(APART, 0, APART + lane * LANE);
            int chunkX = SectionPos.blockToSectionCoord(column.getX());
            int chunkZ = SectionPos.blockToSectionCoord(column.getZ());
            List<long[]> forced = new ArrayList<>();
            for (int dx = -CHUNKS; dx <= CHUNKS; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    level.getChunk(chunkX + dx, chunkZ + dz);
                    if (level.setChunkForced(chunkX + dx, chunkZ + dz, true /* forced */)) {
                        forced.add(new long[] {chunkX + dx, chunkZ + dz});
                    }
                }
            }
            BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
            // 面朝东站着：西头在身后，看不见。
            run(context, "tp " + player.getScoreboardName() + " " + ground.getX() + " " + ground.getY() + " "
                    + ground.getZ() + " -90 0");
            level.getChunkSource().move(player);
            List<BlockPos> road = new ArrayList<>();
            for (int dx = -HALF; dx <= HALF; dx += 2) {
                road.add(column.offset(dx, 0, -ASIDE));
            }
            return new Lane(context, fixture, road, forced);
        }

        Mob walk(UUID visit, double haste) {
            ServerLevel level = context.getLevel();
            int start = HumanoidTravels.start(level, road).orElseThrow();
            check(context, road.get(start).getX() < fixture.player().getX(), "该从玩家身后的西头现身");
            BlockPos feet = HumanoidTravels.ground(level, road.get(start)).orElseThrow();
            return HumanoidTravels.embark(level, feet, visit, Component.literal("过路人"),
                    new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null),
                    new HumanoidTravels.Journey(road, haste), start).orElseThrow();
        }

        void close() {
            forced.forEach(chunk -> context.getLevel().setChunkForced((int) chunk[0], (int) chunk[1], false));
            fixture.close();
            context.succeed();
        }
    }

    @GameTest(maxTicks = TIMEOUT)
    public void walksPastWithoutStoppingAndVanishesUnseen(GameTestHelper context) {
        Lane lane = Lane.open(context, 0);
        ServerPlayer player = lane.fixture().player();
        UUID visit = UUID.randomUUID();
        Mob mob = lane.walk(visit, 1);
        double start = mob.distanceTo(player);
        check(context, start >= HumanoidTravels.NEAREST && start <= HumanoidTravels.FARTHEST, "现身处离玩家 " + start);
        check(context, HumanoidTravels.travelling(mob) && mob.entityTags().contains(HumanoidTravels.TRAVELLER_TAG),
                "上路后没登记");
        double[] nearest = {Double.MAX_VALUE};
        Vec3[] last = {mob.position()};
        long[] looked = {mob.level().getGameTime()};
        int[] hitch = {0, 0};
        each(context, mob, () -> {
            nearest[0] = Math.min(nearest[0], mob.distanceTo(player));
            // 刚上路、快走到头以外的路上不许当场顿住：原版村民隔一阵会自己停一次寻路。
            boolean midway = mob.tickCount > WARM_UP && Math.abs(mob.getX() - player.getX()) < HALF / 2.0;
            hitch[0] = midway && mob.position().subtract(last[0]).horizontalDistance() < STILL ? hitch[0] + 1 : 0;
            hitch[1] = Math.max(hitch[1], hitch[0]);
            jumpOnlyUnseen(context, mob, last, looked);
        });
        waitUntil(context, mob::isRemoved, () -> {
            check(context, nearest[0] < ASIDE + 4, "没从玩家身边走过，最近 " + nearest[0]);
            check(context, last[0].x > player.getX() + HALF / 2.0, "没走过去就不见了：" + last[0]);
            check(context, HumanoidApproaches.unwatched(context.getLevel(), last[0], HumanoidTravels.FARTHEST)
                    || last[0].distanceTo(player.position()) > 48, "在玩家眼前消失：" + last[0]);
            check(context, HumanoidTravels.phase(visit).isEmpty(), "人没了记录还在");
            check(context, hitch[1] <= HITCH, "半路当场顿了 " + hitch[1] + " 刻");
            lane.close();
        });
    }

    /** 路边十几格外有一只没人占的木桶：没活计的村民会看上它当工位，过路的不许拐去占，沿着路走完。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void travellerIgnoresAFreeJobSiteByTheRoad(GameTestHelper context) {
        Lane lane = Lane.open(context, 20);
        BlockPos barrel = HumanoidTravels.ground(context.getLevel(), lane.road().getFirst().offset(BARREL_AHEAD, 0, BARREL_ASIDE))
                .orElseThrow();
        context.getLevel().setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
        Mob mob = lane.walk(UUID.randomUUID(), 1);
        PoiLures.own(context.getLevel(), mob, MemoryModuleType.POTENTIAL_JOB_SITE, barrel);
        double road = lane.road().getFirst().getZ() + 0.5;
        double[] strayed = {0};
        boolean[] tempted = {false};
        each(context, mob, () -> {
            strayed[0] = Math.max(strayed[0], Math.abs(mob.getZ() - road));
            tempted[0] |= PoiLures.drawnTo(mob, barrel);
            check(context, strayed[0] <= OFF_ROAD, "拐去占工位了：离开路 " + strayed[0] + " 格，人在 " + mob.position());
        });
        waitUntil(context, mob::isRemoved, () -> {
            check(context, tempted[0], "前提不成立：一路上原版没领他去那只木桶");
            context.getLevel().setBlockAndUpdate(barrel, Blocks.AIR.defaultBlockState());
            lane.close();
        });
    }

    /** 镇民来回走一趟，路边就是木桶、床、钟：一样都不认；交还、开回 AI 以后，原版照样认。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void travellerClaimsNoFreeJobSiteBedOrBell(GameTestHelper context) {
        Yard yard = Yard.open(context, 22);
        PoiLures lures = PoiLures.place(context, yard.at(-2, 4));
        Villager mob = yard.villager(8);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 0, -8, 0, 8, 0, -8)), "没上路");
        each(context, mob, () -> {
            if (HumanoidTravels.travelling(mob)) {
                check(context, lures.claimed(mob).isEmpty(), "派着走的路上认领了：" + lures.claimed(mob));
            }
        });
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, lures.claimed(mob).isEmpty(), "走了一趟认领了：" + lures.claimed(mob));
            mob.setNoAi(false /* noAi */);
            waitUntil(context, () -> lures.claimedAll(mob), () -> {
                lures.clear();
                yard.close(mob);
            });
        });
    }

    /** 早有家、有活计、有集合处的，派着走一趟回来，三样都还是他的。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void sentVillagerKeepsHisOwnHomeAndWork(GameTestHelper context) {
        Yard yard = Yard.open(context, 23);
        ServerLevel level = context.getLevel();
        PoiLures lures = PoiLures.place(context, yard.at(-2, 4));
        Villager mob = yard.villager(8);
        fisherman(level, mob);
        PoiLures.own(level, mob, MemoryModuleType.HOME, lures.bed());
        PoiLures.own(level, mob, MemoryModuleType.JOB_SITE, lures.barrel());
        PoiLures.own(level, mob, MemoryModuleType.MEETING_POINT, lures.bell());
        String own = lures.claimed(mob);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 0, -8)), "没上路");
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, lures.claimed(mob).equals(own), "原来是 " + own + "，走了一趟成了 " + lures.claimed(mob));
            lures.clear();
            yard.close(mob);
        });
    }

    /** 旁人把看上的工位让给同行：同行正派着走就不让给他，站定交还以后照样让。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void jobSiteIsNotHandedToASentVillager(GameTestHelper context) {
        Yard yard = Yard.open(context, 24);
        ServerLevel level = context.getLevel();
        PoiLures lures = PoiLures.place(context, yard.at(-2, 4));
        Villager mob = yard.villager(8);
        fisherman(level, mob);
        Villager giver = yard.villager(10);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4)), "没上路");
        offer(level, giver, mob, lures.barrel());
        check(context, !mob.getBrain().hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE), "派着走的路上收下了别人让的工位");
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            offer(level, giver, mob, lures.barrel());
            check(context, mob.getBrain().hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE), "交还以后也没人肯让工位给他了");
            lures.clear();
            giver.discard();
            yard.close(mob);
        });
    }

    /** 动身前就看上了路边的木桶：派着走，打它跟前过也不当场就职；交还、开回 AI 以后照样就职。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void passingVillagerTakesNoJobOnTheRoad(GameTestHelper context) {
        Yard yard = Yard.open(context, 25);
        ServerLevel level = context.getLevel();
        BlockPos barrel = HumanoidTravels.ground(level, yard.at(0, 1)).orElseThrow();
        level.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
        Villager mob = yard.villager(8);
        PoiLures.own(level, mob, MemoryModuleType.POTENTIAL_JOB_SITE, barrel);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 0, -8)), "没上路");
        boolean[] passed = {false};
        each(context, mob, () -> {
            if (HumanoidTravels.travelling(mob)) {
                // 原版就是这么判的：看上的工位离他不到 2 格，当场就职。
                passed[0] |= barrel.closerToCenterThan(mob.position(), 2)
                        && mob.getBrain().hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE);
                check(context, !employed(mob), "派着走的路上就职了，人在 " + mob.position());
            }
        });
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, passed[0], "前提不成立：没带着看上的工位从木桶跟前过");
            check(context, !employed(mob), "走了一趟就职了");
            mob.setNoAi(false /* noAi */);
            waitUntil(context, () -> employed(mob), () -> {
                level.setBlockAndUpdate(barrel, Blocks.AIR.defaultBlockState());
                yard.close(mob);
            });
        });
    }

    private static boolean employed(Villager mob) {
        return mob.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE)
                || !mob.getVillagerData().profession().is(VillagerProfession.NONE);
    }

    private static void fisherman(ServerLevel level, Villager mob) {
        // 原版就职也是这两步：换行当、重建大脑；不重建，他还拿没活计的那套去核工位，当场就把工位忘了。
        // 有点经验：没工位又没经验的，原版下一刻就让他丢了行当。
        mob.setVillagerXp(1);
        mob.setVillagerData(mob.getVillagerData().withProfession(level.registryAccess(), VillagerProfession.FISHERMAN));
        mob.refreshBrain(level);
    }

    private static void offer(ServerLevel level, Villager giver, Villager taker, BlockPos site) {
        // 直接跑原版让工位那一件事，不等它自己轮到。
        giver.getBrain().setMemory(MemoryModuleType.POTENTIAL_JOB_SITE, GlobalPos.of(level.dimension(), site));
        giver.getBrain().setMemory(MemoryModuleType.NEAREST_LIVING_ENTITIES, List.of(taker));
        YieldJobSite.create(0.5F).tryStart(level, giver, level.getGameTime());
    }

    /** 过路的半路放手、开回 AI：他就归原版管，自己走去认工位。 */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void releasedTravellerIsFreeAgain(GameTestHelper context) {
        Lane lane = Lane.open(context, 21);
        UUID visit = UUID.randomUUID();
        Mob mob = lane.walk(visit, 1);
        context.runAfterDelay(WARM_UP, () -> {
            HumanoidTravels.release(visit);
            check(context, !HumanoidTravels.travelling(mob), "放了手还登记着");
            BlockPos barrel = HumanoidTravels.ground(context.getLevel(), mob.blockPosition().offset(0, 0, -BARREL_ASIDE))
                    .orElseThrow();
            context.getLevel().setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
            waitUntil(context, () -> mob.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE), () -> {
                context.getLevel().setBlockAndUpdate(barrel, Blocks.AIR.defaultBlockState());
                mob.discard();
                lane.close();
            });
        });
    }

    /** 木桶在路西头往东这么远、往路外这么远；走路时离开路中线最多这么远。 */
    private static final int BARREL_AHEAD = 40;
    private static final int BARREL_ASIDE = 18;
    private static final double OFF_ROAD = 4;

    @GameTest(maxTicks = TIMEOUT)
    public void pausesOnCallAndGoesOn(GameTestHelper context) {
        Lane lane = Lane.open(context, 1);
        ServerPlayer player = lane.fixture().player();
        UUID visit = UUID.randomUUID();
        Mob mob = lane.walk(visit, 1.5);
        waitUntil(context, () -> mob.distanceTo(player) < 12, () -> {
            HumanoidTravels.pause(visit, player);
            Vec3 stopped = mob.position();
            check(context, mob.isNoAi() && mob.getDeltaMovement().horizontalDistanceSqr() == 0, "叫停后没站住");
            check(context, HumanoidTravels.phase(visit).filter(HumanoidTravels.Phase.PAUSED::equals).isPresent(),
                    "叫停后不是停着");
            context.runAfterDelay(60, () -> {
                check(context, mob.position().distanceTo(stopped) < 0.5, "停着却挪了地方");
                HumanoidTravels.resume(visit);
                waitUntil(context, () -> mob.position().distanceTo(stopped) > 10, () -> {
                    check(context, !HumanoidTravels.ahead(visit).isEmpty(), "前头的路点丢了");
                    HumanoidTravels.release(visit);
                    check(context, !HumanoidTravels.travelling(mob)
                            && !mob.entityTags().contains(HumanoidTravels.TRAVELLER_TAG), "放手后还算在路上");
                    mob.discard();
                    lane.close();
                });
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void detourLeadsToThePersonThenBackOnTheRoad(GameTestHelper context) {
        Lane lane = Lane.open(context, 4);
        ServerPlayer player = lane.fixture().player();
        UUID visit = UUID.randomUUID();
        Mob mob = lane.walk(visit, 1.5);
        waitUntil(context, () -> mob.distanceTo(player) < 16, () -> {
            double[] away = {mob.distanceTo(player)};
            boolean[] strayed = {false};
            HumanoidTravels.detour(visit, player.blockPosition(),
                    new HumanoidTravels.Journey(HumanoidTravels.ahead(visit), 1.5));
            each(context, mob, () -> {
                away[0] = Math.min(away[0], mob.distanceTo(player));
                strayed[0] |= away[0] > 3.5 && mob.distanceTo(player) > away[0] + 2;
            });
            waitUntil(context, () -> mob.distanceTo(player) < 3.5, () -> {
                check(context, !strayed[0], "没有直接走到人跟前");
                // 没有下文，等一阵就接着走自己的路。
                waitUntil(context, () -> mob.getX() > player.getX() + 16, () -> {
                    check(context, mob.getZ() < player.getZ() - ASIDE / 2.0, "没回到路上：" + mob.position());
                    HumanoidVisitors.depart(context.getLevel(), visit);
                    lane.close();
                });
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void walledRoadTurnsBackInsteadOfPoppingThrough(GameTestHelper context) {
        Lane lane = Lane.open(context, 2);
        ServerPlayer player = lane.fixture().player();
        ServerLevel level = context.getLevel();
        // 玩家转身朝西看着来路，路在他跟前被一道长玻璃墙截断：看得见，过不去。
        UUID visit = UUID.randomUUID();
        Mob mob = lane.walk(visit, 2);
        int wallX = player.getBlockX() - 8;
        for (int dz = -32; dz <= 32; dz++) {
            BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    new BlockPos(wallX, 0, player.getBlockZ() + dz));
            for (int dy = 0; dy < 4; dy++) {
                level.setBlockAndUpdate(ground.above(dy), Blocks.GLASS.defaultBlockState());
            }
        }
        // 坐标写整数：用例落点可以在千万格外，小数会拼成科学计数，命令不认。
        run(context, "tp " + player.getScoreboardName() + " " + player.getBlockX() + " " + player.getBlockY() + " "
                + player.getBlockZ() + " 90 0");
        check(context, player.getYRot() == 90, "玩家没转过身：" + player.getYRot());
        Vec3[] last = {mob.position()};
        long[] looked = {level.getGameTime()};
        each(context, mob, () -> jumpOnlyUnseen(context, mob, last, looked));
        boolean[] came = {false};
        waitUntil(context, () -> {
            came[0] |= mob.getX() > wallX - 16;
            return came[0] && (mob.isRemoved() || mob.getX() < wallX - 24);
        }, () -> {
            check(context, last[0].x < wallX + 1, "隔着墙穿过去了：" + last[0]);
            HumanoidVisitors.depart(level, visit);
            lane.close();
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void gangSharesOneLightFight(GameTestHelper context) {
        Lane lane = Lane.open(context, 3);
        ServerPlayer player = lane.fixture().player();
        ServerLevel level = context.getLevel();
        List<Mob> gang = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            BlockPos feet = HumanoidTravels.ground(level, player.blockPosition().offset(6, 0, 2 * i - 2)).orElseThrow();
            gang.add(HumanoidVisitors.arrive(level, feet, UUID.randomUUID(), Component.literal("散匪"),
                    new HumanoidVisitors.Guest<>(EntityTypes.VINDICATOR, HumanoidTier.WANDERING_QI)).orElseThrow());
        }
        String party = CrisisFabric.parties().keySet().iterator().next();
        check(context, !CrisisEncounters.challenge(player, party, List.<Mob>of()), "没有人也收了一场");
        waitUntil(context, () -> CrisisEncounters.challenge(player, party, gang), () -> {
            var pending = CrisisEncounters.current(player).orElseThrow().getPending();
            check(context, pending.getRaidersCount() == gang.size(), "只记了 " + pending.getRaidersCount() + " 个");
            check(context, pending.getLeader().equals(gang.getFirst().getStringUUID())
                    && pending.getLeaderTier().equals(HumanoidTier.WANDERING_QI.id()),
                    "头目记成 " + pending.getLeader() + "、" + pending.getLeaderTier());
            gang.forEach(mob -> check(context, mob.getTarget() == player && !mob.isNoAi(), "有人没动手"));
            check(context, !CrisisEncounters.challenge(player, party, gang), "同一伙又收了一场");
            gang.forEach(Mob::discard);
            lane.close();
        });
    }

    /** 定高的路点从屋檐底下过，不上屋顶。 */
    @GameTest(maxTicks = TIMEOUT)
    public void fixedStopsPassUnderTheRoof(GameTestHelper context) {
        Yard yard = Yard.open(context, 5);
        yard.hut(Blocks.OAK_DOOR);
        // 屋子正中那一处写成地表，就该落在屋顶上；写成定高，落在屋里。
        ServerLevel level = context.getLevel();
        check(context, HumanoidTravels.ground(level, yard.at(0, 0)).orElseThrow().getY() > yard.floor() + 2, "屋顶没搭上");
        Mob mob = yard.arrive(6);
        double[] top = {mob.getY()};
        each(context, mob, () -> top[0] = Math.max(top[0], mob.getY()));
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 6, 3, 0)), "没上路");
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, mob.blockPosition().equals(yard.at(0, 0)), "没站到屋里：" + mob.position());
            check(context, top[0] < yard.floor() + 1, "上了屋顶：" + top[0]);
            yard.close(mob);
        });
    }

    /** 从屋里推门出来，回去进了门再消失：玩家一直盯着门，也没看见他凭空出来、凭空没了。 */
    @GameTest(maxTicks = TIMEOUT)
    public void stepsOutOfTheDoorAndGoesBackIn(GameTestHelper context) {
        Yard yard = Yard.open(context, 6);
        ServerLevel level = context.getLevel();
        yard.hut(Blocks.OAK_DOOR);
        check(context, HumanoidTravels.unseen(level, yard.at(0, 0)) && !HumanoidTravels.unseen(level, yard.at(6, 0)),
                "墙挡没挡住视线判反了");
        UUID visit = UUID.randomUUID();
        Mob mob = HumanoidTravels.embark(level, yard.at(0, 0), visit, Component.literal("住户"),
                new HumanoidVisitors.Guest<>(EntityTypes.VINDICATOR, null),
                yard.trip(HumanoidTravels.Finish.HAND_BACK, 0, 3, 6), 0).orElseThrow();
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, mob.blockPosition().equals(yard.at(6, 0)) && mob.isNoAi(), "没在门外站住：" + mob.position());
            check(context, yard.shut(), "出来没随手关门");
            check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.ENTER, 6, 3, 1)), "没往回走");
            ended(context, mob, HumanoidTravels.Outcome.ENTERED, () -> {
                check(context, mob.isRemoved(), "进了门还在");
                check(context, mob.blockPosition().equals(yard.at(1, 0)), "不是在门里那一格没的：" + mob.position());
                check(context, yard.shut(), "人没了门还开着");
                check(context, HumanoidTravels.unseen(level, yard.at(1, 0)), "玩家看着他没的");
                yard.close(mob);
            });
        });
    }

    /** 收尾写了进门，最后一处却在露天：不许当着人消失，站着交还。 */
    @GameTest(maxTicks = TIMEOUT)
    public void neverVanishesInTheOpen(GameTestHelper context) {
        Yard yard = Yard.open(context, 7);
        Mob mob = yard.arrive(8);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.ENTER, 8, 5, 2)), "没上路");
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, !mob.isRemoved() && mob.blockPosition().equals(yard.at(2, 0)), "没站在最后一处：" + mob.position());
            yard.close(mob);
        });
    }

    /** 到了交还的站着不动，叫得动第二趟。 */
    @GameTest(maxTicks = TIMEOUT)
    public void handsBackStandingAndCanBeSentAgain(GameTestHelper context) {
        Yard yard = Yard.open(context, 8);
        Mob mob = yard.arrive(8);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4, 0)), "没上路");
        check(context, !HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4)), "已经在路上又收了一趟");
        ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
            check(context, !HumanoidTravels.travelling(mob) && !mob.entityTags().contains(HumanoidTravels.TRAVELLER_TAG),
                    "交还了还算在路上");
            Vec3 stood = mob.position();
            context.runAfterDelay(60, () -> {
                check(context, mob.position().distanceTo(stood) < 0.1, "站定以后又挪了：" + mob.position());
                check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 0, 4, 8)), "没往回走");
                ended(context, mob, HumanoidTravels.Outcome.ARRIVED, () -> {
                    check(context, mob.blockPosition().equals(yard.at(8, 0)), "没走回去：" + mob.position());
                    yard.close(mob);
                });
            });
        });
    }

    /** 放手、死了、离人太远，各报各的；每趟只报一次。 */
    @GameTest(maxTicks = TIMEOUT)
    public void everyEndingIsReportedOnce(GameTestHelper context) {
        Yard yard = Yard.open(context, 9);
        ServerPlayer player = yard.fixture().player();
        List<HumanoidTravels.Outcome> told = new ArrayList<>();
        Mob freed = yard.arrive(8);
        HumanoidTravels.take(freed, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4, 0));
        HumanoidTravels.whenOver(freed.getUUID(), (mob, outcome) -> told.add(outcome));
        HumanoidTravels.release(freed.getUUID());
        HumanoidTravels.release(freed.getUUID());
        check(context, told.equals(List.of(HumanoidTravels.Outcome.RELEASED)), "放手报的是 " + told);
        check(context, HumanoidTravels.take(freed, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4, 0)), "放手后没再上路");
        HumanoidTravels.whenOver(freed.getUUID(), (mob, outcome) -> told.add(outcome));
        freed.kill(context.getLevel());
        waitUntil(context, () -> told.size() > 1, () -> {
            check(context, told.getLast() == HumanoidTravels.Outcome.DIED, "死了报的是 " + told);
            Mob left = yard.arrive(8);
            HumanoidTravels.take(left, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4, 0));
            HumanoidTravels.whenOver(left.getUUID(), (mob, outcome) -> told.add(outcome));
            run(context, "tp " + player.getScoreboardName() + " " + (player.getBlockX() + 400) + " " + player.getBlockY()
                    + " " + player.getBlockZ());
            waitUntil(context, () -> told.size() > 2, () -> {
                check(context, told.getLast() == HumanoidTravels.Outcome.FAR && left.isRemoved(), "走远报的是 " + told);
                context.runAfterDelay(40, () -> {
                    check(context, told.size() == 3, "多报了：" + told);
                    yard.close(left);
                });
            });
        });
    }

    /** 铁门不开：站在门外交还，说走不通。 */
    @GameTest(maxTicks = TIMEOUT)
    public void ironDoorsStayShut(GameTestHelper context) {
        Yard yard = Yard.open(context, 10);
        yard.hut(Blocks.IRON_DOOR);
        Mob mob = yard.arrive(6);
        check(context, HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.ENTER, 6, 3, 0)), "没上路");
        ended(context, mob, HumanoidTravels.Outcome.BLOCKED, () -> {
            check(context, yard.shut(), "铁门开了");
            check(context, !mob.isRemoved() && mob.getX() > yard.at(2, 0).getX(), "进了铁门：" + mob.position());
            yard.close(mob);
        });
    }

    /** 重进服后没人管的：先问有没有人认，认了就归他，不认的才撤走。 */
    @GameTest(maxTicks = TIMEOUT)
    public void ownerClaimsBeforeOrphansWithdraw(GameTestHelper context) {
        Yard yard = Yard.open(context, 11);
        ServerLevel level = context.getLevel();
        String mine = "meridian_humanoid_test.resident." + UUID.randomUUID();
        boolean[] taken = {false};
        HumanoidTravels.claim(mob -> {
            if (!mob.entityTags().contains(mine)) {
                return false;
            }
            taken[0] = HumanoidTravels.take(mob, yard.trip(HumanoidTravels.Finish.HAND_BACK, 8, 4, 0));
            return true;
        });
        Mob resident = yard.arrive(8);
        Mob stranger = yard.arrive(10);
        resident.addTag(mine);
        for (Mob mob : List.of(resident, stranger)) {
            // 摘下来带着标签重新入世，和区块重新加载时走同一个回调。
            mob.addTag(HumanoidTravels.TRAVELLER_TAG);
            mob.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        }
        Mob[] back = {yard.reload(resident), yard.reload(stranger)};
        waitUntil(context, () -> taken[0] && !back[1].entityTags().contains(HumanoidTravels.TRAVELLER_TAG), () -> {
            check(context, HumanoidTravels.travelling(back[0]), "认回来的没接着走");
            check(context, !HumanoidTravels.travelling(back[1]), "没人认的也上了路");
            ended(context, back[0], HumanoidTravels.Outcome.ARRIVED, () -> {
                HumanoidVisitors.depart(level, back[1].getUUID());
                yard.close(back[0]);
            });
        });
    }

    /** 一块平地，玩家站在东头朝西看；正中可以搭一间朝东开门的小屋。横坐标从屋子正中往东数。 */
    private record Yard(GameTestHelper context, Lane lane, BlockPos middle, BlockPos door) {
        private static final int REACH = 14;
        private static final int WALL = 2;

        static Yard open(GameTestHelper context, int at) {
            Lane lane = Lane.open(context, at);
            ServerLevel level = context.getLevel();
            BlockPos feet = lane.fixture().player().blockPosition();
            for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-REACH, -1, -REACH / 2), feet.offset(REACH, 6, REACH / 2))) {
                level.setBlockAndUpdate(pos, pos.getY() < feet.getY() ? Blocks.STONE.defaultBlockState()
                        : Blocks.AIR.defaultBlockState());
            }
            run(context, "tp " + lane.fixture().player().getScoreboardName() + " " + (feet.getX() + 12) + " " + feet.getY()
                    + " " + feet.getZ() + " 90 0");
            return new Yard(context, lane, feet, feet.east(WALL));
        }

        CrisisTestPlayer fixture() {
            return lane.fixture();
        }

        int floor() {
            return middle.getY();
        }

        BlockPos at(int east, int south) {
            return middle.offset(east, 0, south);
        }

        /** 五格见方、三格高的石头屋，东墙正中一扇门。 */
        void hut(Block kind) {
            ServerLevel level = context.getLevel();
            for (int dx = -WALL; dx <= WALL; dx++) {
                for (int dz = -WALL; dz <= WALL; dz++) {
                    for (int dy = 0; dy <= 3; dy++) {
                        if (dy == 3 || Math.abs(dx) == WALL || Math.abs(dz) == WALL) {
                            level.setBlockAndUpdate(middle.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
                        }
                    }
                }
            }
            var lower = kind.defaultBlockState().setValue(DoorBlock.FACING, Direction.WEST);
            level.setBlock(door, lower.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER), Block.UPDATE_CLIENTS);
            level.setBlock(door.above(), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), Block.UPDATE_CLIENTS);
            check(context, shut(), "门没装上");
        }

        boolean shut() {
            var level = context.getLevel();
            return List.of(door, door.above()).stream().map(level::getBlockState)
                    .allMatch(state -> state.getBlock() instanceof DoorBlock && !state.getValue(DoorBlock.OPEN));
        }

        Mob arrive(int east) {
            return HumanoidVisitors.arrive(context.getLevel(), at(east, 0), UUID.randomUUID(), Component.literal("住户"),
                    new HumanoidVisitors.Guest<>(EntityTypes.VINDICATOR, null)).orElseThrow();
        }

        Villager villager(int east) {
            return HumanoidVisitors.arrive(context.getLevel(), at(east, 0), UUID.randomUUID(), Component.literal("镇民"),
                    new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null)).orElseThrow();
        }

        HumanoidTravels.Journey trip(HumanoidTravels.Finish finish, int... east) {
            return new HumanoidTravels.Journey(Arrays.stream(east)
                    .mapToObj(dx -> HumanoidTravels.Stop.fixed(at(dx, 0))).toList(), 1, finish);
        }

        Mob reload(Mob mob) {
            var level = context.getLevel();
            var saved = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            mob.saveWithoutId(saved);
            Mob again = (Mob) mob.getType().create(level, EntitySpawnReason.LOAD);
            again.load(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved.buildResult()));
            check(context, level.addFreshEntity(again), "没能重新入世");
            return again;
        }

        void close(Mob mob) {
            HumanoidVisitors.depart(context.getLevel(), mob.getUUID());
            lane.close();
        }
    }

    /** 等这一趟完，核对报的结果。 */
    private static void ended(GameTestHelper context, Mob mob, HumanoidTravels.Outcome expected, Runnable then) {
        List<HumanoidTravels.Outcome> told = new ArrayList<>();
        HumanoidTravels.whenOver(mob.getUUID(), (who, outcome) -> told.add(outcome));
        waitUntil(context, () -> !told.isEmpty(), () -> {
            check(context, told.equals(List.of(expected)), "该报 " + expected + "，报的是 " + told + "，人在 " + mob.position());
            then.run();
        });
    }

    private static void each(GameTestHelper context, Mob mob, Runnable each) {
        // 人还在就每 tick 查一次。
        if (!mob.isRemoved()) {
            each.run();
            context.runAfterDelay(1, () -> each(context, mob, each));
        }
    }

    private static void jumpOnlyUnseen(GameTestHelper context, Mob mob, Vec3[] last, long[] looked) {
        // 用例框架的逐刻回调会隔几刻才轮到一次，这几刻里照常走的路要扣掉。
        long now = mob.level().getGameTime();
        double moved = mob.position().distanceTo(last[0]) - PACE * Math.max(0, now - looked[0] - 1);
        looked[0] = now;
        if (moved > JUMP) {
            check(context, HumanoidApproaches.unwatched(mob.level(), mob.position(), HumanoidTravels.FARTHEST),
                    "过路人在玩家看得见的地方冒了出来：" + mob.position());
        }
        last[0] = mob.position();
    }
}
