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
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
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
    /** 换步前这么多刻抛起来；初速 0.42（一次起跳）约 12 刻落地，换步后 14 刻还没到下一次换步。 */
    private static final int LAUNCH_BEFORE = 4;
    private static final double LAUNCH = 0.42;
    private static final int LANDED = 14;
    private static final int LAUNCH_LANE = 26;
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

    /**
     * 换步那一刻正被打得离地：落地就得接着走，不许把路清了、原地站满下一个 20 刻
     * （黑店掌柜挨第二下偶尔跑不开就是这样）。在换步前 4 刻把人抛起来，落地后 5 刻手里得有路。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void leaverKnockedIntoTheAirWalksOnAsSoonAsItLands(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, LAUNCH_LANE);
        Mob guest = leaver(context, player, HIDDEN_GAP);
        int now = context.getLevel().getServer().getTickCount();
        int wait = CrisisEngine.STEP_TICKS + Math.floorMod(-LAUNCH_BEFORE - now, CrisisEngine.STEP_TICKS);
        context.runAfterDelay(wait, () -> {
            check(context, guest.onGround(), "前提不成立：抛起来以前就离地");
            guest.setDeltaMovement(0, LAUNCH, 0);
            boolean[] skipped = new boolean[1];
            context.runAfterDelay(LAUNCH_BEFORE, () -> skipped[0] = !guest.onGround());
            context.runAfterDelay(LAUNCH_BEFORE + LANDED, () -> {
                check(context, skipped[0], "前提不成立：换步那一刻没离地");
                check(context, guest.onGround(), "前提不成立：还没落地");
                check(context, guest.getNavigation().isInProgress(), "落地了却没接着走，站在 " + guest.blockPosition());
                guest.discard();
                finish(context, fixture);
            });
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

    /**
     * 站位隔一道墙就在旁边，可路要绕到巷子那头再折回来（镇里西门岗的样子）：绕路时直线越走越远，不许当成走不动挪走，要自己走到。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void detourAroundAWallIsNotTakenForStuck(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 15);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        UUID visit = UUID.randomUUID();
        Mob guest = overTheWall(context, player, visit, spot);
        Vec3[] last = {guest.position()};
        double[] farthest = {0};
        watch(context, guest, () -> {
            double moved = guest.position().distanceTo(last[0]);
            check(context, moved <= JUMP, "绕路走着却被挪走：" + last[0] + " → " + guest.position() + "，站位 "
                    + spot.toShortString());
            last[0] = guest.position();
            farthest[0] = Math.max(farthest[0], guest.position().distanceTo(Vec3.atBottomCenterOf(spot)));
        });
        waitUntil(context, () -> phase(visit).filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, phase(visit).orElseThrow() == HumanoidApproaches.Phase.ARRIVED,
                    "绕得过去却放弃了：" + guest.position() + "，站位 " + spot.toShortString());
            check(context, guest.blockPosition().equals(spot), "没站到站位：" + guest.position());
            check(context, farthest[0] > LANE_LENGTH - 2, "前提不成立：没绕远路，最远只到 " + farthest[0] + " 格");
            HumanoidApproaches.release(visit);
            guest.discard();
            finish(context, fixture);
        });
    }

    /** 半路上站位被封死：没有路了就早早放弃，不原地耗到超时，也不挪进走不通的地方。 */
    @GameTest(maxTicks = TIMEOUT)
    public void sealedSpotIsGivenUpEarly(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 16);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        UUID visit = UUID.randomUUID();
        Mob guest = overTheWall(context, player, visit, spot);
        // 站位那条巷子的口封上。
        for (int dz = -LANE_WIDTH; dz <= LANE_WIDTH; dz++) {
            column(context, spot.offset(LANE_LENGTH, 0, dz));
        }
        long sealed = context.getTick();
        Vec3[] last = {guest.position()};
        watch(context, guest, () -> {
            check(context, guest.position().distanceTo(last[0]) <= JUMP || !HumanoidApproaches.onTheWay(guest),
                    "挪进了走不通的地方：" + last[0] + " → " + guest.position());
            last[0] = guest.position();
        });
        waitUntil(context, () -> phase(visit).filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, phase(visit).orElseThrow() == HumanoidApproaches.Phase.FAILED, "站位封死了却算走到");
            long took = context.getTick() - sealed;
            check(context, took <= GIVE_UP_WITHIN, "站位封死了还耗了 " + took + " 刻才放弃");
            guest.discard();
            HumanoidApproaches.release(visit);
            finish(context, fixture);
        });
    }

    /** 巷子长、半宽、墙高；封死后最晚多少刻放弃（原来要耗满 1200 刻）。 */
    private static final int LANE_LENGTH = 25;
    private static final int LANE_WIDTH = 2;
    private static final int LANE_WALL = 4;
    private static final int GIVE_UP_WITHIN = 800;

    private static Mob overTheWall(GameTestHelper context, ServerPlayer player, UUID visit, BlockPos spot) {
        // 两条东西向的死巷并排，西头封死、东头敞口，中间隔一道墙；站位在北巷西头，来客放到南巷西头，和站位只隔着墙。
        int gap = LANE_WIDTH + 1;
        for (int dx = -LANE_WALL - 1; dx <= LANE_LENGTH; dx++) {
            column(context, spot.offset(dx, 0, -gap));
            column(context, spot.offset(dx, 0, gap));
            column(context, spot.offset(dx, 0, gap * 3));
        }
        for (int dz = -gap; dz <= gap * 3; dz++) {
            column(context, spot.offset(-LANE_WALL - 1, 0, dz));
        }
        var form = new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null);
        Optional<Mob> comer = Optional.empty();
        for (int tries = 0; tries < FRONT_TRIES && comer.isEmpty(); tries++) {
            comer = HumanoidVisitors.approachSpot(player, visit, Component.literal("来客"), form, spot).map(mob -> mob);
        }
        check(context, comer.isPresent(), "前提不成立：没有走得到站位的起点");
        Mob guest = comer.get();
        Vec3 beside = Vec3.atBottomCenterOf(spot.offset(0, 0, gap * 2));
        guest.getNavigation().stop();
        guest.teleportTo(beside.x, beside.y, beside.z);
        return guest;
    }

    private static void column(GameTestHelper context, BlockPos feet) {
        for (int dy = 0; dy < LANE_WALL; dy++) {
            context.getLevel().setBlockAndUpdate(feet.above(dy), Blocks.STONE.defaultBlockState());
        }
    }

    /**
     * 动身前就看上了背后二十几格外的一只木桶（镇里到处是）：原版每刻都领他过去占，走来的人不许掉头，要一路走到站位。
     */
    @GameTest(maxTicks = TIMEOUT, environment = PoiLures.DAYTIME)
    public void walkerIgnoresAFreeJobSiteBehind(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 17);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        BlockPos barrel = spot.offset(0, 0, WALK_FROM + BARREL_BEHIND);
        context.getLevel().setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
        UUID visit = UUID.randomUUID();
        var form = new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null);
        Mob guest = HumanoidVisitors.approachSpot(player, visit, Component.literal("来客"), form, spot).orElseThrow();
        Vec3 from = Vec3.atBottomCenterOf(spot.offset(0, 0, WALK_FROM));
        guest.getNavigation().stop();
        guest.teleportTo(from.x, from.y, from.z);
        PoiLures.own(context.getLevel(), guest, MemoryModuleType.POTENTIAL_JOB_SITE, barrel);
        double[] nearest = {Double.MAX_VALUE};
        boolean[] tempted = {false};
        watch(context, guest, () -> {
            double left = guest.position().distanceTo(Vec3.atBottomCenterOf(spot));
            nearest[0] = Math.min(nearest[0], left);
            tempted[0] |= PoiLures.drawnTo(guest, barrel);
            check(context, left <= nearest[0] + JUMP, "掉头去占工位了：离站位最近到过 " + nearest[0] + " 格，现在 " + left);
        });
        waitUntil(context, () -> phase(visit).filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, phase(visit).orElseThrow() == HumanoidApproaches.Phase.ARRIVED, "没走到站位：" + guest.position());
            check(context, guest.blockPosition().equals(spot), "没站到站位：" + guest.position());
            check(context, tempted[0], "前提不成立：一路上原版没领他去那只木桶");
            HumanoidApproaches.release(visit);
            guest.discard();
            context.getLevel().setBlockAndUpdate(barrel, Blocks.AIR.defaultBlockState());
            finish(context, fixture);
        });
    }

    /** 从站位外这么远起步，木桶再往后这么远。 */
    private static final int WALK_FROM = 30;
    private static final int BARREL_BEHIND = 24;

    /** 路边摆着木桶、床、钟：走来的一路上一样都不认；到了、放了手，原版接回去照样认。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void walkerClaimsNoFreeJobSiteBedOrBell(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 24);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        PoiLures lures = PoiLures.place(context, spot.offset(3, 0, WALK_FROM / 2));
        UUID visit = UUID.randomUUID();
        Mob guest = towards(player, visit, spot);
        Vec3 from = Vec3.atBottomCenterOf(spot.offset(0, 0, WALK_FROM));
        guest.getNavigation().stop();
        guest.teleportTo(from.x, from.y, from.z);
        watch(context, guest, () -> {
            if (HumanoidApproaches.onTheWay(guest)) {
                check(context, lures.claimed(guest).isEmpty(), "走来的路上认领了：" + lures.claimed(guest));
            }
        });
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.ARRIVED::equals).isPresent(), () -> {
            check(context, lures.claimed(guest).isEmpty(), "走来一趟认领了：" + lures.claimed(guest));
            HumanoidApproaches.release(visit);
            guest.setNoAi(false /* noAi */);
            waitUntil(context, () -> lures.claimedAll(guest), () -> {
                guest.discard();
                lures.clear();
                finish(context, fixture);
            });
        });
    }

    /** 没被派路的原版村民照旧认工位：同时有人正走在来的路上，他也自己走到木桶跟前认下来。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void ordinaryVillagerStillTakesAJob(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 18);
        UUID visit = UUID.randomUUID();
        Mob walker = summon(context, player, visit, EntityTypes.VILLAGER);
        var level = context.getLevel();
        Mob resident = EntityTypes.VILLAGER.create(level, EntitySpawnReason.EVENT);
        BlockPos home = ground(context, player.blockPosition().offset(-JOB_AWAY, 0, 0));
        resident.setPos(Vec3.atBottomCenterOf(home));
        level.addFreshEntity(resident);
        // 只摆一只：走在路上的那位不许来抢这个名额。
        BlockPos barrel = barrel(context, home.offset(-JOB_AWAY, 0, 0));
        check(context, HumanoidApproaches.onTheWay(walker), "前提不成立：没有人正走在路上");
        takesTheJob(context, resident, () -> {
            clear(context, barrel);
            resident.discard();
            walker.discard();
            HumanoidApproaches.release(visit);
            finish(context, fixture);
        });
    }

    /** 拦的只有走路目标：正走来的人被原版叫去别处，去处不变、看照样看过去；放手以后去处也归原版。 */
    @GameTest(maxTicks = TIMEOUT)
    public void onlyTheWalkTargetIsKept(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 19);
        UUID visit = UUID.randomUUID();
        Mob guest = summon(context, player, visit, EntityTypes.VILLAGER);
        var brain = guest.getBrain();
        BlockPos lure = guest.blockPosition().offset(JOB_AWAY, 0, 0);
        var road = brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow();
        BehaviorUtils.setWalkAndLookTargetMemories(guest, lure, 0.5F, 1);
        check(context, brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow() == road, "走在路上，去处却被改了");
        check(context, brain.getMemory(MemoryModuleType.LOOK_TARGET).orElseThrow().currentBlockPosition().equals(lure),
                "连看向哪儿也拦了");
        HumanoidApproaches.release(visit);
        BehaviorUtils.setWalkAndLookTargetMemories(guest, lure, 0.5F, 1);
        check(context, brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow().getTarget().currentBlockPosition()
                .equals(lure), "放手了还拦着去处");
        guest.discard();
        finish(context, fixture);
    }

    /** 走完了：到了站位、发起方放手，他就去认站位外的那只木桶。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void arrivedGuestIsFreeAgain(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 20);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        BlockPos barrel = barrel(context, spot.offset(JOB_AWAY, 0, 0));
        UUID visit = UUID.randomUUID();
        Mob guest = towards(player, visit, spot);
        // 从站位正南走来：起点是随机的，定下来好算他从站位走到木桶有多远。
        Vec3 from = Vec3.atBottomCenterOf(spot.offset(0, 0, WALK_FROM));
        guest.getNavigation().stop();
        guest.teleportTo(from.x, from.y, from.z);
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.ARRIVED::equals).isPresent(), () -> {
            HumanoidApproaches.release(visit);
            guest.setNoAi(false /* noAi */);
            takesTheJob(context, guest, () -> {
                clear(context, barrel);
                guest.discard();
                finish(context, fixture);
            });
        });
    }

    /** 走不通超时：转成撤走，人真的走开、不站着；剧情半路把他留下，他就归原版管。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void timedOutGuestWalksOffAndIsFreeAgain(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 21);
        wall(context, player.blockPosition());
        UUID visit = UUID.randomUUID();
        Mob guest = HumanoidVisitors.approach(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null),
                new HumanoidApproaches.Plan(32, 64, 5, GIVE_UP_AFTER)).orElseThrow();
        waitUntil(context, () -> phase(visit).filter(HumanoidApproaches.Phase.FAILED::equals).isPresent(), () -> {
            check(context, HumanoidVisitors.withdrawing(guest) && !guest.isNoAi(), "超时了却没撤走");
            Vec3 from = guest.position();
            waitUntil(context, () -> guest.position().distanceTo(from) >= WALKED_OFF, () -> {
                check(context, !guest.isRemoved(), "前提不成立：还没走出几格就收掉了");
                HumanoidApproaches.release(visit);
                CrisisRaiders.dismiss(guest.getUUID());
                guest.removeTag(CrisisArrivals.RAIDER_TAG);
                // 摆在背着玩家的那一侧：玩家四周有墙，摆反了木桶落在墙里，谁也走不到。
                int outward = guest.getX() < player.getX() ? -JOB_AWAY : JOB_AWAY;
                BlockPos barrel = barrel(context, guest.blockPosition().offset(outward, 0, 0));
                check(context, Math.abs(barrel.getX() - player.getBlockX()) > WALL_RADIUS + 1, "前提不成立：木桶摆进墙里了");
                takesTheJob(context, guest, () -> {
                    clear(context, barrel);
                    guest.discard();
                    finish(context, fixture);
                });
            });
        });
    }

    /** 路上挨打：这趟作废，躲够了回到岗位、交还以后，他照样去认工位。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void struckGuestIsFreeAgain(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 22);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        UUID visit = UUID.randomUUID();
        Mob guest = towards(player, visit, spot);
        HumanoidReactions.assign(guest, RUNNER, "walker", spot);
        context.runAfterDelay(SLACK, () -> {
            var level = context.getLevel();
            guest.hurtServer(level, level.damageSources().playerAttack(player), 1.0F);
            check(context, !HumanoidApproaches.onTheWay(guest) && HumanoidReactions.busy(guest), "挨了打还当他在走来的路上");
            waitUntil(context, () -> !HumanoidReactions.busy(guest), () -> {
                check(context, guest.isAlive() && !guest.isRemoved(), "有岗位的人挨了打就没了");
                guest.setNoAi(false /* noAi */);
                BlockPos barrel = barrel(context, guest.blockPosition().offset(JOB_AWAY, 0, 0));
                takesTheJob(context, guest, () -> {
                    clear(context, barrel);
                    guest.discard();
                    finish(context, fixture);
                });
            });
        });
    }

    /** 打他的人一直站在岗位跟前：回了岗、交还以后也不再记这笔账，原版照样管得了他。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void returnedGuestHoldsNoGrudge(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 25);
        BlockPos spot = player.blockPosition().offset(3, 0, 0);
        Mob guest = towards(player, UUID.randomUUID(), spot);
        HumanoidReactions.assign(guest, RUNNER, "walker", spot);
        context.runAfterDelay(SLACK, () -> {
            var level = context.getLevel();
            guest.hurtServer(level, level.damageSources().playerAttack(player), 1.0F);
            check(context, HumanoidReactions.busy(guest), "挨了打没有反应");
            // 原版隔 20 刻才核一次受击，离打人的 6 格外才忘；走得快的人忘不掉。这里每刻补上，次次都是那种情形。
            watch(context, guest, () -> {
                if (HumanoidReactions.busy(guest)) {
                    guest.getBrain().setMemory(MemoryModuleType.HURT_BY_ENTITY, player);
                }
            });
            waitUntil(context, () -> !HumanoidReactions.busy(guest), () -> {
                check(context, !guest.getBrain().hasMemoryValue(MemoryModuleType.HURT_BY_ENTITY), "回了岗还记着打他的人");
                guest.setNoAi(false /* noAi */);
                BlockPos barrel = barrel(context, guest.blockPosition().offset(JOB_AWAY, 0, 0));
                takesTheJob(context, guest, () -> {
                    clear(context, barrel);
                    guest.discard();
                    finish(context, fixture);
                });
            });
        });
    }

    /** 路上被移除：记录随人一起没；同一次来访再来的那一位不带着上一位的「在路上」。 */
    @GameTest(maxTicks = JOB_TIMEOUT, environment = PoiLures.DAYTIME)
    public void removedGuestLeavesNoRoadBehind(GameTestHelper context) {
        CrisisTestPlayer fixture = CrisisTestPlayer.create(context);
        ServerPlayer player = fixture.player();
        stand(context, player, 23);
        UUID visit = UUID.randomUUID();
        Mob first = summon(context, player, visit, EntityTypes.VILLAGER);
        first.discard();
        waitUntil(context, () -> phase(visit).isEmpty(), () -> {
            BlockPos feet = ground(context, player.blockPosition().offset(-JOB_AWAY, 0, 0));
            Mob second = HumanoidVisitors.arrive(context.getLevel(), feet, visit, Component.literal("来客")).orElseThrow();
            check(context, second != first, "前提不成立：交回的是已移除的那一位");
            second.setNoAi(false /* noAi */);
            BlockPos barrel = barrel(context, feet.offset(-JOB_AWAY, 0, 0));
            takesTheJob(context, second, () -> {
                clear(context, barrel);
                second.discard();
                finish(context, fixture);
            });
        });
    }

    /** 原版重新管得了他：没人派路了，他自己走到木桶跟前、认下这份活计。 */
    private static void takesTheJob(GameTestHelper context, Mob villager, Runnable then) {
        check(context, !HumanoidReactions.led(villager) && !HumanoidTravels.travelling(villager), "没人派路了还登记着");
        Vec3 from = villager.position();
        waitUntil(context, () -> villager.getBrain().hasMemoryValue(MemoryModuleType.JOB_SITE), () -> {
            double walked = villager.position().distanceTo(from);
            check(context, walked >= JOB_AWAY / 2.0, "没走过去就认下了工位，只挪了 " + walked + " 格");
            then.run();
        });
    }

    private static BlockPos barrel(GameTestHelper context, BlockPos column) {
        BlockPos at = ground(context, column);
        context.getLevel().setBlockAndUpdate(at, Blocks.BARREL.defaultBlockState());
        return at;
    }

    private static void clear(GameTestHelper context, BlockPos... blocks) {
        for (BlockPos block : blocks) {
            context.getLevel().setBlockAndUpdate(block, Blocks.AIR.defaultBlockState());
        }
    }

    private static Mob towards(ServerPlayer player, UUID visit, BlockPos spot) {
        return HumanoidVisitors.approachSpot(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null), spot).orElseThrow();
    }

    /** 走一趟再去认工位，要这么久。 */
    private static final int JOB_TIMEOUT = 3600;
    /** 木桶离人几格。 */
    private static final int JOB_AWAY = 12;
    private static final int GIVE_UP_AFTER = 300;
    /** 撤走的人走出这么远才算真在走；再远就可能没人看见、收掉了。 */
    private static final double WALKED_OFF = 3;
    /** 挨打就跑、躲一小会儿走回岗位的人。 */
    private static final String RUNNER = "meridian_humanoid_test:approach_runner";

    static {
        HumanoidReactions.define(RUNNER, new HumanoidReactions.Profile(HumanoidReactions.Kind.FLEE, null, 40, 0, false));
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
