package dev.kizuna.meridian.humanoid.fabric;

import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.check;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.run;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.waitUntil;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * 从远处走来：生成在所有玩家看不见的地方、离玩家 32–64 格；自己走到 5 格内停下、关 AI；走在路上的不打人；
 * 走不通时从不在玩家眼前冒出来，超时转成撤走、没人看见才消失；被找的人下线，路上的来客当场清走。
 */
public final class HumanoidApproachGameTest {
    private static final int TIMEOUT = 1600;
    private static final int APART = -12288;
    private static final int LANE = 512;
    private static final int CHUNKS = 5;
    private static final java.util.Map<UUID, java.util.List<long[]>> FORCED = new java.util.HashMap<>();
    private static final double JUMP = 2.5;
    /** 走到 5 格内就停，停下时不该贴到玩家身上。 */
    private static final double NOT_IN_FACE = 2;
    private static final int WALL_RADIUS = 9;
    private static final int WALL_HEIGHT = 4;
    /** 往东挪这么远：离所有用例的场地都远，那里的区块没加载。 */
    private static final int UNLOADED = 8192;
    /** 比「看得见」的范围（48 格）再远几格。 */
    private static final int FAR_AWAY = 54;
    /** 一路跟着、离 16 格以上。 */
    private static final int FOLLOW_GAP = 20;
    /** 贴身跟着。 */
    private static final int CLOSE_GAP = 8;
    /** 被石头挡住看不见的撤走者离玩家这么远：在 GONE_GAP 以内。 */
    private static final int HIDDEN_GAP = 5;
    private static final int SLACK = 40;
    /** 看坑底的玩家站在几格高的石柱上。4 格时来客若贴着坑壁靠玩家的一侧，视线刚好被坑沿擦住（差 0.005 格）；5 格有余量。 */
    private static final int PERCH = 5;
    /** 查西边没载：玩家往西这么远（落在没加票的区块里）。 */
    private static final int SIDE_PROBE = 40;

    @GameTest(maxTicks = TIMEOUT)
    public void villagerSpawnsUnseenFarAwayAndWalksUp(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 0);
        UUID visit = UUID.randomUUID();
        Mob guest = summon(context, player, visit, EntityTypes.VILLAGER);
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.ARRIVED::equals).isPresent(), () -> {
            check(context, guest.distanceTo(player) <= HumanoidApproaches.Plan.DEFAULT.stopWithin() + 0.5,
                    "到了却离玩家 " + guest.distanceTo(player) + " 格");
            check(context, guest.isNoAi() && !guest.entityTags().contains(HumanoidApproaches.WALKER_TAG),
                    "到了以后没停下交给发起方");
            check(context, guest.getDeltaMovement().horizontalDistanceSqr() == 0,
                    "停下了身上还留着走路的速度：" + guest.getDeltaMovement());
            check(context, guest.distanceTo(player) >= NOT_IN_FACE, "走到玩家脸上才停：" + guest.distanceTo(player));
            HumanoidApproaches.release(visit);
            // 走开按步行，逃命放开跑。
            HumanoidVisitors.withdraw(guest, player.getUUID());
            check(context, !guest.isNoAi() && !CrisisRaiders.retreats().get(guest.getUUID()).fleeing(),
                    "告辞走开却当成逃命");
            HumanoidVisitors.flee(guest, player.getUUID());
            check(context, CrisisRaiders.retreats().get(guest.getUUID()).fleeing(), "逃命却按步行走");
            guest.discard();
            finish(context, fixture);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void humanoidWalksUpWithoutAttacking(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 1);
        float health = player.getHealth();
        UUID visit = UUID.randomUUID();
        Mob guest = summon(context, player, visit, EntityTypes.VINDICATOR);
        watch(context, guest, () -> check(context, guest.getTarget() == null, "走在路上的来客盯上了 "
                + guest.getTarget()));
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.ARRIVED::equals).isPresent(), () -> {
            check(context, player.getHealth() >= health, "走来路上打了玩家：" + player.getHealth());
            HumanoidApproaches.release(visit);
            guest.discard();
            finish(context, fixture);
        });
    }

    /** 长路原版一次算不完，要分几截：截与截之间人不许停下来。 */
    @GameTest(maxTicks = TIMEOUT)
    public void longWalkNeverPausesHalfway(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 14);
        UUID visit = UUID.randomUUID();
        var plan = new HumanoidApproaches.Plan(58, 64, 5, 1200);
        Mob guest = HumanoidVisitors.approach(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.WANDERING_TRADER, null), plan).orElseThrow();
        Vec3[] last = {guest.position()};
        int[] still = {0};
        boolean[] walking = {false};
        watch(context, guest, () -> {
            boolean moved = guest.position().distanceTo(last[0]) > STILL;
            last[0] = guest.position();
            walking[0] |= moved;
            still[0] = moved || !walking[0] || !HumanoidApproaches.onTheWay(guest) ? 0 : still[0] + 1;
            check(context, still[0] <= PAUSE, "走到一半停了 " + still[0] + " 刻：离玩家 " + guest.distanceTo(player));
        });
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.ARRIVED::equals).isPresent(), () -> {
            HumanoidApproaches.release(visit);
            guest.discard();
            finish(context, fixture);
        });
    }

    /** 一刻挪不到这么远算站着；连着站这么多刻算停下来了。 */
    private static final double STILL = 0.03;
    private static final int PAUSE = 2;

    @GameTest(maxTicks = TIMEOUT)
    public void walledOffGuestNeverPopsUpInSightAndLeavesUnseen(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 2);
        wall(context, player.blockPosition());
        UUID visit = UUID.randomUUID();
        var plan = new HumanoidApproaches.Plan(32, 64, 5, 400);
        Mob guest = HumanoidVisitors.approach(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null), plan).orElseThrow();
        Vec3[] last = {guest.position()};
        Consumer<Mob> noPop = mob -> {
            if (mob.position().distanceTo(last[0]) > JUMP) {
                check(context, HumanoidApproaches.unwatched(mob.level(), mob.position(), plan.farthest()),
                        "来客在玩家看得见的地方冒了出来：" + mob.position());
            }
            last[0] = mob.position();
        };
        watch(context, guest, () -> noPop.accept(guest));
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.FAILED::equals).isPresent(), () -> {
            check(context, CrisisRaiders.retreating(guest), "超时没转成撤走");
            waitUntil(context, guest::isRemoved, () -> {
                check(context, guest.getRemovalReason() == Entity.RemovalReason.DISCARDED,
                        "不是撤走消失的：" + guest.getRemovalReason());
                check(context, CrisisRetreats.unwatched(guest), "玩家看得见时就消失了");
                finish(context, fixture);
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void leavingPlayerTakesTheWalkerAway(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 3);
        UUID visit = UUID.randomUUID();
        Mob guest = summon(context, player, visit, EntityTypes.VILLAGER);
        release(context, player);
        fixture.close();
        check(context, guest.isRemoved() && phase(visit).isEmpty(), "被找的人下线后来客还在路上");
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void unreachableWalkerIsStillTakenAwayWhenPlayerLeaves(GameTestHelper context) {
        // 来客挪进没加载的区块：实体分区不可访问，按 uuid 查不到它。再叫一次要交回同一位，下线时也照样清走、不留孤儿。
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 4);
        UUID visit = UUID.randomUUID();
        Mob guest = summon(context, player, visit, EntityTypes.VILLAGER);
        guest.setPos(guest.getX() + UNLOADED, guest.getY(), guest.getZ());
        check(context, !guest.isRemoved() && context.getLevel().getEntity(visit) == null,
                "前提不成立：挪进没加载的区块后按 uuid 还查得到来客");
        Optional<? extends Mob> again = HumanoidVisitors.approach(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null));
        check(context, again.isPresent() && again.get() == guest, "同一次来访又叫了一位：" + again);
        release(context, player);
        fixture.close();
        check(context, guest.isRemoved() && guest.getRemovalReason() == Entity.RemovalReason.DISCARDED,
                "查不到的来客在被找的人下线后没清走：" + guest.getRemovalReason());
        check(context, phase(visit).isEmpty(), "来访记录还在");
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void unreachableVisitorIsReboundAndDepartedByVisit(GameTestHelper context) {
        // 赴约的来客挪进没加载的区块：实体分区不可访问，按 uuid 查不到它。再赴约要交回同一位，散场时也照样清走。
        context.setBlock(new BlockPos(1, 1, 1), Blocks.STONE);
        BlockPos feet = context.absolutePos(new BlockPos(1, 2, 1));
        UUID visit = UUID.randomUUID();
        Optional<? extends Mob> arrived =
                HumanoidVisitors.arrive(context.getLevel(), feet, visit, Component.literal("来客"));
        check(context, arrived.isPresent(), "来客没到场");
        Mob guest = arrived.get();
        guest.setPos(guest.getX() + UNLOADED, guest.getY(), guest.getZ());
        check(context, !guest.isRemoved() && context.getLevel().getEntity(visit) == null,
                "前提不成立：挪进没加载的区块后按 uuid 还查得到来客");
        Optional<? extends Mob> again =
                HumanoidVisitors.arrive(context.getLevel(), feet, visit, Component.literal("来客"));
        check(context, again.isPresent() && again.get() == guest, "同一次赴约没交回在场的那一位：" + again);
        HumanoidVisitors.depart(context.getLevel(), visit);
        check(context, guest.isRemoved() && guest.getRemovalReason() == Entity.RemovalReason.DISCARDED,
                "查不到的来客散场后没清走：" + guest.getRemovalReason());
        context.succeed();
    }

    /** 上一位撤走时卸载了、撤退那边还没放掉，同一次赴约再请来的人不带着「在撤」（不然认不回来，剧情卡住）。 */
    @GameTest(maxTicks = TIMEOUT)
    public void freshGuestOfAnOldVisitIsNotLeaving(GameTestHelper context) {
        context.setBlock(new BlockPos(1, 1, 1), Blocks.STONE);
        BlockPos feet = context.absolutePos(new BlockPos(1, 2, 1));
        UUID visit = UUID.randomUUID();
        Mob first = HumanoidVisitors.arrive(context.getLevel(), feet, visit, Component.literal("来客"))
                .orElseThrow(() -> new AssertionError("来客站不住：" + feet));
        HumanoidVisitors.withdraw(first, visit);
        check(context, HumanoidVisitors.withdrawing(first), "前提不成立：告辞了却没在撤");
        first.discard();
        Mob second = HumanoidVisitors.arrive(context.getLevel(), feet, visit, Component.literal("来客"))
                .orElseThrow(() -> new AssertionError("再请时站不住：" + feet));
        check(context, second != first, "前提不成立：再请交回的是已移除的那一位");
        check(context, !HumanoidVisitors.withdrawing(second), "新请来的人带着上一位的「在撤」");
        second.discard();
        context.succeed();
    }

    /** 撤走的人走到离所有玩家足够远（出了「看得见」的范围）就消失，不管还看不看得见（orch 12-16）。 */
    @GameTest(maxTicks = TIMEOUT)
    public void leaverFarFromEveryoneIsRemovedEvenInPlainSight(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 5);
        Mob guest = leaver(context, player, FAR_AWAY);
        context.runAfterDelay(CrisisRetreats.MIN_TICKS + SLACK, () -> {
            check(context, guest.isRemoved(), "离所有人 " + guest.distanceTo(player) + " 格了还留着");
            finish(context, fixture);
        });
    }

    /**
     * 撤走的人被挡住（摊棚后、墙后）看不见，但还在玩家几步外：不许就此消失，要走远到 {@link CrisisRetreats#GONE_GAP}
     * 格外（orch 12-18：鬼市摊主躲在棚后撤了 60 刻就原地没了）。来客关在石头匣里走不开，过了 MIN_TICKS 还得在。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void hiddenLeaverCloseByIsNotRemovedOnTheSpot(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 9);
        Mob guest = leaver(context, player, HIDDEN_GAP);
        box(context, guest);
        context.runAfterDelay(CrisisRetreats.MIN_TICKS + SLACK, () -> {
            check(context, CrisisRetreats.unwatched(guest), "前提不成立：石头匣里的来客玩家看得见");
            check(context, guest.distanceTo(player) < CrisisRetreats.GONE_GAP, "前提不成立：来客离玩家 "
                    + guest.distanceTo(player) + " 格");
            check(context, !guest.isRemoved(), "看不见但就在 " + HIDDEN_GAP + " 格外，撤了 "
                    + (CrisisRetreats.MIN_TICKS + SLACK) + " 刻就原地消失：" + guest.getRemovalReason());
            check(context, CrisisRaiders.retreating(guest), "还在却不在撤了");
            guest.discard();
            finish(context, fixture);
        });
    }

    /** 被人一路跟着盯着的撤走者：走了一阵后离所有人 16 格外就消失，不会因为一直有人看着就永远不走。 */
    @GameTest(maxTicks = CrisisRetreats.FOLLOWED_TICKS + TIMEOUT)
    public void followedLeaverIsRemovedAfterAWhile(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 6);
        Mob guest = leaver(context, player, FOLLOW_GAP);
        follow(context, player, guest, FOLLOW_GAP);
        context.runAfterDelay(CrisisRetreats.FOLLOWED_TICKS + SLACK, () -> {
            check(context, guest.isRemoved(), "被跟着走了这么久还留着，离玩家 " + guest.distanceTo(player));
            finish(context, fixture);
        });
    }

    /**
     * 贴身跟着（16 格内）也有尽头：撤了 3 分钟就不再等它走远，但那一刻有人看着就接着等；看不见了下一步就消失
     * （orch 12-18：到了最后期限也不许当着人原地没了）。
     */
    @GameTest(maxTicks = CrisisRetreats.LAST_TICKS + TIMEOUT)
    public void closelyFollowedLeaverIsRemovedAtTheLast(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 7);
        Mob guest = leaver(context, player, CLOSE_GAP);
        java.util.concurrent.atomic.AtomicBoolean following = new java.util.concurrent.atomic.AtomicBoolean(true);
        watch(context, guest, () -> {
            if (following.get()) {
                followStep(context, player, guest, CLOSE_GAP);
            }
        });
        context.runAfterDelay(CrisisRetreats.LAST_TICKS + SLACK, () -> {
            check(context, !CrisisRetreats.unwatched(guest), "前提不成立：贴身跟着却看不见来客");
            check(context, !guest.isRemoved(), "贴身跟了 3 分钟、还被人看着，就当面消失：" + guest.getRemovalReason());
            following.set(false);
            box(context, guest);
            context.runAfterDelay(CrisisEngine.STEP_TICKS + SLACK, () -> {
                check(context, guest.distanceTo(player) < CrisisRetreats.GONE_GAP, "前提不成立：来客离玩家 "
                        + guest.distanceTo(player) + " 格，算不到最后期限头上");
                check(context, guest.isRemoved(), "过了最后期限、也没人看得见了，还留着");
                finish(context, fixture);
            });
        });
    }

    /**
     * 走不出去（寻路一直回空）的撤走者到最后期限：有人看着就接着等，看不见的那一刻才消失（orch 12-18 12:43）。
     * 来客落进两格深的坑里爬不出来，玩家站在高处看得见坑底；3 分钟后还得在，坑口盖上石头后下一步消失。
     */
    @GameTest(maxTicks = CrisisRetreats.LAST_TICKS + TIMEOUT)
    public void stuckLeaverAtTheLastWaitsUntilUnseen(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 10);
        Mob guest = leaver(context, player, HIDDEN_GAP);
        var level = context.getLevel();
        BlockPos mouth = guest.blockPosition();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -3; dy <= -1; dy++) {
                    boolean hole = dx == 0 && dz == 0 && dy > -3;
                    level.setBlockAndUpdate(mouth.offset(dx, dy, dz),
                            hole ? Blocks.AIR.defaultBlockState() : Blocks.STONE.defaultBlockState());
                }
            }
        }
        BlockPos base = player.blockPosition();
        for (int dy = 0; dy < PERCH; dy++) {
            level.setBlockAndUpdate(base.above(dy), Blocks.STONE.defaultBlockState());
        }
        player.teleportTo(base.getX() + 0.5, base.getY() + PERCH, base.getZ() + 0.5);
        player.level().getChunkSource().move(player);
        player.setXRot(45);
        context.runAfterDelay(CrisisRetreats.MIN_TICKS + SLACK, () ->
                check(context, guest.getY() < mouth.getY() - 1 && !CrisisRetreats.unwatched(guest),
                        "前提不成立：来客没落到坑底或玩家看不见坑底，y " + guest.getY()));
        context.runAfterDelay(CrisisRetreats.LAST_TICKS + SLACK, () -> {
            check(context, !CrisisRetreats.unwatched(guest), "前提不成立：高处的玩家看不见坑底的来客");
            check(context, guest.getY() < mouth.getY() - 1, "前提不成立：来客爬出了坑，y " + guest.getY());
            check(context, !guest.isRemoved(), "走不出去的人到了最后期限，被人看着就原地消失：" + guest.getRemovalReason());
            level.setBlockAndUpdate(mouth, Blocks.STONE.defaultBlockState());
            context.runAfterDelay(CrisisEngine.STEP_TICKS + SLACK, () -> {
                check(context, CrisisRetreats.unwatched(guest), "前提不成立：坑口盖上了还看得见");
                check(context, guest.isRemoved(), "坑口盖上、没人看得见了，过了最后期限还留着");
                finish(context, fixture);
            });
        });
    }

    /**
     * 一侧区块没载（只给玩家所在区块和东边加强制票，西边不载）：玩家盯着站位，来客只从载入的东边走来，
     * 生成点和一路上都不在玩家眼前冒出，走到站位；没载的西边不生成、也不因此一直不来（orch 12-17 13:38）。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void guestWalksInFromTheLoadedSideWhenOneSideIsUnloaded(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 8, 0 /* 西边一个区块也不载 */);
        var level = context.getLevel();
        int loadedFrom = SectionPos.blockToSectionCoord(player.getBlockX()) << 4;
        BlockPos spot = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, player.blockPosition().north(4));
        player.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(spot));
        BlockPos west = player.blockPosition().west(SIDE_PROBE);
        check(context, !level.isPositionEntityTicking(west), "前提不成立：西边 " + west.toShortString() + " 的区块在跑实体");
        check(context, HumanoidVisitors.seen(level, spot), "前提不成立：站位没被看着，测不了走来");
        UUID visit = UUID.randomUUID();
        var form = new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null);
        Mob[] guest = {null};
        Vec3[] last = {null};
        waitUntil(context, () -> {
            if (guest[0] == null) {
                HumanoidVisitors.enter(player, visit, Component.literal("来客"), form, spot).ifPresent(mob -> {
                    guest[0] = mob;
                    last[0] = mob.position();
                    check(context, mob.getX() >= loadedFrom, "生成在没载的西边：" + mob.position() + "，载入的从 x " + loadedFrom);
                    check(context, level.isPositionEntityTicking(mob.blockPosition()), "生成在不跑实体的区块：" + mob.position());
                    check(context, HumanoidApproaches.unwatched(level, mob.position(), HumanoidVisitors.WIDER.farthest()),
                            "生成在玩家看得见的地方：" + mob.position());
                });
                return false;
            }
            Mob mob = guest[0];
            check(context, !mob.isRemoved(), "来客半路没了：" + mob.getRemovalReason());
            if (mob.position().distanceTo(last[0]) > JUMP) {
                check(context, HumanoidApproaches.unwatched(level, mob.position(), HumanoidVisitors.WIDER.farthest()),
                        "来客在玩家看得见的地方冒了出来：" + last[0] + " → " + mob.position());
            }
            last[0] = mob.position();
            check(context, mob.getX() >= loadedFrom - 1, "来客走进了没载的西边：" + mob.position());
            return HumanoidVisitors.ready(mob);
        }, () -> {
            check(context, guest[0].blockPosition().distManhattan(spot) <= 2, "走到了却没站上站位：" + guest[0].position()
                    + "，站位 " + spot.toShortString());
            HumanoidApproaches.release(visit);
            guest[0].discard();
            finish(context, fixture);
        });
    }

    /**
     * 站位在三面围着的摊棚里，正面是柜台、上头压着活板门檐，只有东侧走得进去（照鬼市药摊原样搭）：
     * 来客从正面那头来，要绕到东侧进去站好，不许在柜台前跳到超时。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void stallKeeperGoesRoundTheCounter(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 11);
        BlockPos spot = player.blockPosition().offset(0, 0, -STALL_AHEAD);
        stall(context.getLevel(), spot);
        // 玩家在柜台外朝北看着摊位：来客多半从他身后（正面那头）来。
        player.setYRot(180);
        player.setYHeadRot(180);
        player.setXRot(0);
        var form = new HumanoidVisitors.Guest<>(EntityTypes.WANDERING_TRADER, null);
        Mob plain = HumanoidVisitors.arrive(context.getLevel(), spot.offset(0, 0, STALL_AHEAD + 1), UUID.randomUUID(),
                Component.literal("照原版寻路的人"), form).orElseThrow();
        plain.setOnGround(true);
        var over = plain.getNavigation().createPath(spot, 0);
        boolean climbs = false;
        for (int i = 0; over != null && i < over.getNodeCount(); i++) {
            climbs |= over.getNodePos(i).getY() > spot.getY();
        }
        check(context, climbs, "前提不成立：原版寻路没领人翻柜台：" + over);
        plain.discard();
        // 摊子自己也挡视线，摊后那一片同样看不见：从那头来的不算，重请到从正面来为止。
        UUID candidate = UUID.randomUUID();
        Mob comer = HumanoidVisitors.approachSpot(player, candidate, Component.literal("摊主"), form, spot).orElseThrow();
        for (int tries = 1; tries < FRONT_TRIES && comer.getZ() <= spot.getZ() + 2; tries++) {
            HumanoidApproaches.release(candidate);
            comer.discard();
            candidate = UUID.randomUUID();
            comer = HumanoidVisitors.approachSpot(player, candidate, Component.literal("摊主"), form, spot).orElseThrow();
        }
        UUID visit = candidate;
        Mob guest = comer;
        check(context, guest.getZ() > spot.getZ() + 2, "前提不成立：来客不是从正面那头来：" + guest.position());
        waitUntil(context, () -> phase(visit).filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, phase(visit).orElseThrow() == HumanoidApproaches.Phase.ARRIVED,
                    "没走到摊后就放弃了：" + guest.position() + "，站位 " + spot.toShortString());
            check(context, guest.blockPosition().equals(spot), "没站到摊后：" + guest.position());
            HumanoidApproaches.release(visit);
            guest.discard();
            finish(context, fixture);
        });
    }

    /** 站位旁几格外立着一个掠夺者：原版村民、流浪商人见了就躲，走来的人照样走到站位。 */
    @GameTest(maxTicks = TIMEOUT)
    public void villagerWalksUpBesideAPillager(GameTestHelper context) {
        walksUpBesideAPillager(context, 12, EntityTypes.VILLAGER);
    }

    @GameTest(maxTicks = TIMEOUT)
    public void traderWalksUpBesideAPillager(GameTestHelper context) {
        walksUpBesideAPillager(context, 13, EntityTypes.WANDERING_TRADER);
    }

    private static void walksUpBesideAPillager(GameTestHelper context, int lane,
                                               net.minecraft.world.entity.EntityType<? extends Mob> type) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, lane);
        BlockPos spot = ground(context, player.blockPosition().offset(0, 0, STALL_AHEAD));
        Mob pillager = HumanoidVisitors.arrive(context.getLevel(), ground(context, spot.offset(PILLAGER_GAP, 0, 0)),
                UUID.randomUUID(), Component.literal("掠夺者"),
                new HumanoidVisitors.Guest<>(EntityTypes.PILLAGER, null)).orElseThrow();
        UUID visit = UUID.randomUUID();
        Mob guest = HumanoidVisitors.approachSpot(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(type, null), spot).orElseThrow();
        waitUntil(context, () -> phase(visit).filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, phase(visit).orElseThrow() == HumanoidApproaches.Phase.ARRIVED,
                    "旁边有掠夺者就走不到站位：" + guest.position() + "，站位 " + spot.toShortString());
            HumanoidApproaches.release(visit);
            guest.discard();
            pillager.discard();
            finish(context, fixture);
        });
    }

    private static BlockPos ground(GameTestHelper context, BlockPos column) {
        return context.getLevel().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
    }

    /** 掠夺者离站位几格：在村民（15 格）、流浪商人（15 格）躲它的范围以内。 */
    private static final int PILLAGER_GAP = 4;

    private static final int FRONT_TRIES = 30;
    /** 玩家站在摊位正面这么多格外。 */
    private static final int STALL_AHEAD = 5;

    private static void stall(ServerLevel level, BlockPos spot) {
        // 每层自北（-3）往南（2）、自西（-4）往东（3）；站位在第 0 行第 0 列。
        // # 石头 f 栅栏 l 原木 b 木桶 s 倒楼梯 t 上半活板门 w 蛛网 p 陶罐 c 蜡烛 e 讲台 r 花盆 k 骷髅头 . 空
        String[][] layers = {
                {".######.", ".f....l.", "..b.bb..", "..s.....", "..stb#..", ".f.pw.lf"},
                {".######.", ".f....l.", "..b.....", "..b.....", "..kecr..", ".f.....f"},
                {"........", ".tt...l.", ".tt.....", ".tt.....", ".tttttt.", "ff.tttt."},
                {"........", ".######.", ".######.", ".######.", ".######.", "........"}};
        var eaves = Blocks.SPRUCE_TRAPDOOR.defaultBlockState()
                .setValue(net.minecraft.world.level.block.TrapDoorBlock.HALF,
                        net.minecraft.world.level.block.state.properties.Half.TOP);
        var counter = Blocks.SPRUCE_STAIRS.defaultBlockState()
                .setValue(net.minecraft.world.level.block.StairBlock.FACING, net.minecraft.core.Direction.EAST)
                .setValue(net.minecraft.world.level.block.StairBlock.HALF,
                        net.minecraft.world.level.block.state.properties.Half.TOP);
        for (int y = 0; y < layers.length; y++) {
            for (int row = 0; row < layers[y].length; row++) {
                for (int column = 0; column < layers[y][row].length(); column++) {
                    var state = switch (layers[y][row].charAt(column)) {
                        case '#' -> Blocks.STONE.defaultBlockState();
                        case 'f' -> Blocks.SPRUCE_FENCE.defaultBlockState();
                        case 'l' -> Blocks.SPRUCE_LOG.defaultBlockState();
                        case 'b' -> Blocks.BARREL.defaultBlockState();
                        case 's' -> counter;
                        case 't' -> eaves;
                        case 'w' -> Blocks.COBWEB.defaultBlockState();
                        case 'p' -> Blocks.DECORATED_POT.defaultBlockState();
                        case 'c' -> Blocks.CANDLE.defaultBlockState();
                        case 'e' -> Blocks.LECTERN.defaultBlockState();
                        case 'r' -> Blocks.POTTED_WITHER_ROSE.defaultBlockState();
                        case 'k' -> Blocks.SKELETON_SKULL.defaultBlockState();
                        default -> Blocks.AIR.defaultBlockState();
                    };
                    level.setBlockAndUpdate(spot.offset(column - 4, y, row - 3), state);
                }
            }
        }
    }

    private static Mob leaver(GameTestHelper context, ServerPlayer player, int ahead) {
        // 玩家朝南站，来客落在正前方 ahead 格，随即告辞走开。
        BlockPos feet = context.getLevel().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                player.blockPosition().offset(0, 0, ahead));
        player.setYRot(0);
        player.setYHeadRot(0);
        player.setXRot(0);
        Mob guest = HumanoidVisitors.arrive(context.getLevel(), feet, UUID.randomUUID(), Component.literal("告辞的人"))
                .orElseThrow(() -> new AssertionError("来客站不住：" + feet));
        HumanoidVisitors.withdraw(guest, player.getUUID());
        check(context, CrisisRaiders.retreating(guest), "告辞了却没在撤");
        return guest;
    }

    private static void follow(GameTestHelper context, ServerPlayer player, Mob guest, int gap) {
        // 每刻挪到来客背后 gap 格、脸朝着他，像一路跟着看。
        watch(context, guest, () -> followStep(context, player, guest, gap));
    }

    private static void followStep(GameTestHelper context, ServerPlayer player, Mob guest, int gap) {
        // 这一刻挪到来客背后 gap 格、脸朝着他。
        {
            Vec3 back = player.position().subtract(guest.position()).multiply(1, 0, 1);
            Vec3 dir = back.lengthSqr() < 1.0E-4 ? new Vec3(0, 0, -1) : back.normalize();
            Vec3 at = guest.position().add(dir.scale(gap));
            BlockPos ground = context.getLevel().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                    BlockPos.containing(at));
            player.teleportTo(at.x, ground.getY(), at.z);
            player.level().getChunkSource().move(player);
            Vec3 look = guest.getEyePosition().subtract(player.getEyePosition());
            float yaw = (float) (Math.toDegrees(Math.atan2(look.z, look.x)) - 90);
            player.setYRot(yaw);
            player.setYHeadRot(yaw);
            player.setXRot((float) -Math.toDegrees(Math.atan2(look.y, look.horizontalDistance())));
        }
    }

    private static Mob summon(GameTestHelper context, ServerPlayer player, UUID visit,
                              net.minecraft.world.entity.EntityType<? extends Mob> type) {
        // 叫一位来客走来，查生成点：32–64 格、所有玩家看不见。
        Optional<? extends Mob> guest = HumanoidVisitors.approach(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(type, null));
        check(context, guest.isPresent(), "找不到看不见又走得到的落脚点");
        Mob mob = guest.get();
        double distance = mob.distanceTo(player);
        check(context, distance >= HumanoidApproaches.Plan.DEFAULT.nearest() - 1
                && distance <= HumanoidApproaches.Plan.DEFAULT.farthest() + 1, "生成点离玩家 " + distance + " 格");
        check(context, HumanoidApproaches.unwatched(mob.level(), mob.position(), HumanoidApproaches.Plan.DEFAULT
                .farthest()), "生成在玩家看得见的地方：" + mob.position());
        check(context, phase(visit).filter(HumanoidApproaches.Phase.WALKING::equals).isPresent()
                && HumanoidApproaches.onTheWay(mob), "生成后没在路上");
        return mob;
    }

    private static Optional<HumanoidApproaches.Phase> phase(UUID visit) {
        return HumanoidApproaches.phase(visit);
    }

    private static void box(GameTestHelper context, Mob guest) {
        // 拿石头把来客脚下这一格四面加顶围死：走不开，外面也看不见。
        BlockPos feet = guest.blockPosition();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 0; dy <= 2; dy++) {
                    if (dx != 0 || dz != 0 || dy == 2) {
                        context.getLevel().setBlockAndUpdate(feet.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
                    }
                }
            }
        }
    }

    private static void watch(GameTestHelper context, Mob guest, Runnable each) {
        // 来客还在就每 tick 查一次。
        if (guest.isRemoved()) {
            return;
        }
        each.run();
        context.runAfterDelay(1, () -> watch(context, guest, each));
    }

    private static void stand(GameTestHelper context, ServerPlayer player, int lane) {
        stand(context, player, lane, CHUNKS);
    }

    private static void stand(GameTestHelper context, ServerPlayer player, int lane, int westChunks) {
        // 送到远离场地和招敌用例的平地上；四周 6 个区块先生成好，生成点那一圈都要读得到地面。
        // westChunks：往西载几个区块（小于 CHUNKS 时西边那几列不生成、不加票，测「一侧没载」）。
        BlockPos column = context.absolutePos(BlockPos.ZERO).offset(APART, 0, APART + lane * LANE);
        int chunkX = SectionPos.blockToSectionCoord(column.getX());
        int chunkZ = SectionPos.blockToSectionCoord(column.getZ());
        // GameTest 只推进结构所在区块的实体刻，远处的来客生成了也不会走；给这一圈区块加强制加载票，收场时放掉。
        var forced = new java.util.ArrayList<long[]>();
        for (int dx = -westChunks; dx <= CHUNKS; dx++) {
            for (int dz = -CHUNKS; dz <= CHUNKS; dz++) {
                context.getLevel().getChunk(chunkX + dx, chunkZ + dz);
                if (context.getLevel().setChunkForced(chunkX + dx, chunkZ + dz, true /* forced */)) {
                    forced.add(new long[] {chunkX + dx, chunkZ + dz});
                }
            }
        }
        FORCED.put(player.getUUID(), forced);
        BlockPos ground = context.getLevel().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
        run(context, "tp " + player.getScoreboardName() + " " + ground.getX() + " " + ground.getY() + " "
                + ground.getZ());
        player.level().getChunkSource().move(player);
    }

    private static void wall(GameTestHelper context, BlockPos center) {
        // 玩家四周一圈透明的玻璃墙：看得见外面，外面的人进不来。
        var level = context.getLevel();
        for (int dx = -WALL_RADIUS; dx <= WALL_RADIUS; dx++) {
            for (int dz = -WALL_RADIUS; dz <= WALL_RADIUS; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != WALL_RADIUS) {
                    continue;
                }
                BlockPos column = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                        center.offset(dx, 0, dz));
                for (int dy = -1; dy < WALL_HEIGHT; dy++) {
                    level.setBlockAndUpdate(column.above(dy), Blocks.GLASS.defaultBlockState());
                }
            }
        }
    }

    private static void release(GameTestHelper context, ServerPlayer player) {
        // 放掉本用例加的强制加载票。
        for (long[] chunk : FORCED.getOrDefault(player.getUUID(), java.util.List.of())) {
            context.getLevel().setChunkForced((int) chunk[0], (int) chunk[1], false /* forced */);
        }
        FORCED.remove(player.getUUID());
    }

    private static void finish(GameTestHelper context, CrisisTestPlayer fixture) {
        release(context, fixture.player());
        fixture.close();
        context.succeed();
    }
}
