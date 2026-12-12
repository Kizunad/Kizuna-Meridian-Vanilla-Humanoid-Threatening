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

    private static void watch(GameTestHelper context, Mob guest, Runnable each) {
        // 来客还在就每 tick 查一次。
        if (guest.isRemoved()) {
            return;
        }
        each.run();
        context.runAfterDelay(1, () -> watch(context, guest, each));
    }

    private static void stand(GameTestHelper context, ServerPlayer player, int lane) {
        // 送到远离场地和招敌用例的平地上；四周 6 个区块先生成好，生成点那一圈都要读得到地面。
        BlockPos column = context.absolutePos(BlockPos.ZERO).offset(APART, 0, APART + lane * LANE);
        int chunkX = SectionPos.blockToSectionCoord(column.getX());
        int chunkZ = SectionPos.blockToSectionCoord(column.getZ());
        // GameTest 只推进结构所在区块的实体刻，远处的来客生成了也不会走；给这一圈区块加强制加载票，收场时放掉。
        var forced = new java.util.ArrayList<long[]>();
        for (int dx = -CHUNKS; dx <= CHUNKS; dx++) {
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
