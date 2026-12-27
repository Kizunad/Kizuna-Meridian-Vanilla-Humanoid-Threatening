package dev.kizuna.meridian.humanoid.fabric;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 来客从远处走来：在所有玩家都看不见的地方、离被找的玩家 32–64 格处生成，沿原版导航走到他身边。
 * 走不动时只在没人看得见的时候往近处挪一段，绝不在玩家眼前出现；超时就转成撤走（走远、没人看见才消失）。
 * 到了以后停下、转向玩家、关掉自己的 AI，接下来由发起方接管。发起方按 {@link #phase} 看走到哪一步。
 */
public final class HumanoidApproaches {
    /** 走在路上的来客带这个标签；重进服后没人认领的按撤走处理。 */
    public static final String WALKER_TAG = "meridian_humanoid.approaching";
    /** 全服同时走在路上的来客上限：路边一场戏（镖车十五人）的人一起走来也放得下。 */
    public static final int MAX_WALKING = 24;
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/approach");
    private static final int STEP_TICKS = 10;
    private static final int SPOT_TRIES = 16;
    private static final int SPAWN_TRIES = 3;
    private static final int MAX_RISE = 6;
    private static final int CLIFF_DROP = 3;
    private static final double HEAD_HEIGHT = 1.6;
    private static final double WATCH_MARGIN = 16;
    private static final double PROGRESS = 1.0;
    private static final int STUCK_TICKS = 100;
    private static final double HOP_MIN_GAIN = 8;
    /** 走到落脚点的卡住了又挪不动：过这么多刻再试一次。 */
    private static final int RETRY_TICKS = 40;
    /** 连着这么多次卡住都没有路通到落脚点，就不等超时，早早放弃，让发起方从别处重来。 */
    private static final int DEAD_ENDS = 5;
    private static final double HOP_NEAREST_MARGIN = 12;
    /**
     * 走到落脚点的，寻路路长上限放到跟踪距离的几倍。原版寻路每看一次邻格就把「走了多远」盖成眼下这条路的，更绕的也盖，
     * 宽巷里绕一圈实走 56 格会记成 96 格；上限只有 64 时判成走不到，人就走去隔墙最近的那一格站着。
     */
    private static final double DETOUR = 2;
    private static final Map<UUID, Walk> WALKS = new HashMap<>();
    private static final Map<UUID, Integer> ORPHANS = new HashMap<>();


    /** 走到哪一步。 */
    public enum Phase {
        /** 还在路上。 */
        WALKING,
        /** 到了玩家身边，已停下，AI 已关。 */
        ARRIVED,
        /** 超时没走到，已转成撤走；人消失后查不到。 */
        FAILED
    }

    /**
     * 怎么走来。
     *
     * @param nearest 生成点离玩家最近几格
     * @param farthest 生成点离玩家最远几格
     * @param stopWithin 走到离玩家几格内算到了
     * @param timeoutTicks 走多久还没到就放弃
     */
    public record Plan(double nearest, double farthest, double stopWithin, int timeoutTicks) {
        /** 规矩里的默认：32–64 格外生成，走到 5 格内，一分钟走不到就放弃。 */
        public static final Plan DEFAULT = new Plan(32, 64, 5, 1200);

        public Plan {
            if (!(stopWithin > 0 && nearest > stopWithin && farthest >= nearest) || timeoutTicks <= 0) {
                throw new IllegalArgumentException("走来的距离或时限不对：" + nearest + "–" + farthest + "，停在 "
                        + stopWithin + " 格，" + timeoutTicks + " tick");
            }
        }
    }

    private static final class Walk {
        private final UUID player;
        private final Plan plan;
        /** 走到这一点（摊位、座位、擂台位）；为空就是走到玩家身边。 */
        private final BlockPos spot;
        private final int started;
        // 手上直接拿着来客：区块方块已加载、实体分区还不可访问时，按 uuid 查不到它，引用照样能用。
        private Mob guest;
        private Phase phase = Phase.WALKING;
        private double best = Double.MAX_VALUE;
        /** 剩下的路最短到过几格。 */
        private double bestWay = Double.MAX_VALUE;
        /** 连着几次卡住时没有路通到落脚点。 */
        private int deadEnds;
        private int movedAt;
        /** 上次派路时他站的地方。 */
        private Vec3 steeredAt = Vec3.ZERO;

        private Walk(UUID player, Plan plan, BlockPos spot, int started, Mob guest) {
            this.player = player;
            this.plan = plan;
            this.spot = spot;
            this.started = started;
            this.movedAt = started;
            this.guest = guest;
        }
    }

    private HumanoidApproaches() {
        // 只有静态登记表，服务端主线程读写。
    }

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(HumanoidApproaches::tick);
        ServerPlayerEvents.LEAVE.register(HumanoidApproaches::left);
        // 加载回调里不能删实体也不能改它的 AI，先记下，下一步再看还有没有人认领。
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob && entity.entityTags().contains(WALKER_TAG)
                    && !WALKS.containsKey(entity.getUUID())) {
                ORPHANS.put(entity.getUUID(), level.getServer().getTickCount());
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            WALKS.clear();
            ORPHANS.clear();
        });
    }

    static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                HumanoidVisitors.Guest<T> form, Plan plan) {
        return approach(player, visit, name, form, plan, null);
    }

    /**
     * 同 {@link #approach}，但走到指定的落脚点（摊位、座位、擂台位）停下，转向玩家。生成点按离这一点
     * {@code plan.nearest()}–{@code plan.farthest()} 格、所有玩家都看不见来取；{@code plan.stopWithin()} 是离那一点几格算到，
     * 到了贴到那一格正中。室内的点由原版寻路从门外走进来。
     */
    static <T extends Mob> Optional<T> approachSpot(ServerPlayer player, UUID visit, Component name,
                                                    HumanoidVisitors.Guest<T> form, BlockPos spot, Plan plan) {
        return approach(player, visit, name, form, plan, spot);
    }

    private static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                        HumanoidVisitors.Guest<T> form, Plan plan, BlockPos spot) {
        // 同一次来访已经在路上就交回在路上的那一个。
        var type = form.type();
        Walk existing = WALKS.get(visit);
        if (existing != null) {
            Optional<Mob> walking = guest(player.level().getServer(), visit, existing)
                    .filter(mob -> mob.level() == player.level() && type.tryCast(mob) != null);
            if (walking.isPresent()) {
                return Optional.of(type.tryCast(walking.get()));
            }
        }
        if (!fits(player) || walking() >= MAX_WALKING) {
            return Optional.empty();
        }
        ServerLevel level = player.level();
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        int spawned = 0;
        int noStart = 0;
        int noArrive = 0;
        int detached = 0;
        int noPath = 0;
        String lastNoPath = "";
        for (int attempt = 0; attempt < SPOT_TRIES && spawned < SPAWN_TRIES; attempt++) {
            Optional<BlockPos> start = candidate(player, around(player, spot), plan.nearest(), plan.farthest(), random);
            if (start.isEmpty()) {
                noStart++;
                continue;
            }
            Optional<T> arrived = HumanoidVisitors.arrive(level, start.get(), visit, name, form);
            if (arrived.isEmpty()) {
                noArrive++;
                continue;
            }
            spawned++;
            T guest = arrived.get();
            reach(guest, plan.farthest());
            if (spot != null) {
                guest.getNavigation().setRequiredPathLength((float) (DETOUR * (plan.farthest() + WATCH_MARGIN)));
            }
            guest.setNoAi(false /* noAi */);
            // 落在实体分区还不可访问的区块里（方块已加载、实体还没挂上）的不要：既走不动，日后撤走按 uuid 也找不到它。
            if (level.getEntity(visit) != guest) {
                detached++;
                guest.discard();
                continue;
            }
            if (!closesIn(guest, player, spot)) {
                noPath++;
                lastNoPath = start.get().toShortString() + " → " + pathEnd(guest, spot);
                guest.discard();
                continue;
            }
            guest.addTag(WALKER_TAG);
            Walk walk = new Walk(player.getUUID(), plan, spot, level.getServer().getTickCount(), guest);
            walk.best = remaining(guest, player, walk);
            WALKS.put(visit, walk);
            MISSED.remove(visit);
            steer(guest, player, walk);
            LOGGER.info("来客 {} 从 {} 走向{}（{} 格）", visit, start.get(),
                    spot == null ? "玩家 " + player.getScoreboardName() : "落脚点 " + spot.toShortString(),
                    Math.round(walk.best));
            return Optional.of(guest);
        }
        // 找不到起点时隔一阵记一笔为什么（没有看不见的落脚点 / 生成不了 / 实体没挂上 / 走不到），免得悄悄一直等。
        int now = level.getServer().getTickCount();
        Integer last = MISSED.get(visit);
        if (last == null || now - last >= MISS_LOG_TICKS) {
            MISSED.put(visit, now);
            LOGGER.info("来客 {} 找不到起点走向{}（{}–{} 格）：无落脚点 {}，生成不了 {}，实体没挂上 {}，走不到 {}{}", visit,
                    spot == null ? "玩家 " + player.getScoreboardName() : "落脚点 " + spot.toShortString(),
                    Math.round(plan.nearest()), Math.round(plan.farthest()), noStart, noArrive, detached, noPath,
                    lastNoPath.isEmpty() ? "" : "（末次 " + lastNoPath + "）");
        }
        return Optional.empty();
    }

    /** 每次来访上回记「找不到起点」的服务器刻，隔 {@link #MISS_LOG_TICKS} 才再记。 */
    private static final Map<UUID, Integer> MISSED = new HashMap<>();
    private static final int MISS_LOG_TICKS = 200;

    /** 这次来访走到哪一步；没在走、或已经消失了为空。 */
    public static Optional<Phase> phase(UUID visit) {
        return Optional.ofNullable(WALKS.get(visit)).map(walk -> walk.phase);
    }

    /** 发起方接管以后放掉这次来访的记录（不动实体）。 */
    public static void release(UUID visit) {
        WALKS.remove(visit);
        MISSED.remove(visit);
    }

    /**
     * 走来的路上挨了打：这趟不走了，脚下交给挨打的反应（不放手的话每一步都会把他领回玩家跟前，还手的也盯不上人）。
     * 之后 {@link #phase} 为空；人还在，去留由发起方定。没在走的不动。
     */
    static void interrupt(Mob mob) {
        if (onTheWay(mob)) {
            settle(mob, WALKS.remove(mob.getUUID()));
            mob.removeTag(WALKER_TAG);
        }
    }

    /** 这一个是不是正走在来的路上。 */
    public static boolean onTheWay(Mob mob) {
        Walk walk = WALKS.get(mob.getUUID());
        return walk != null && walk.phase == Phase.WALKING;
    }

    /** 这个人此刻正照类人派的路走着（走来、过路、逃、躲、回岗、撤）：原版认床、认工位、认钟那几样先停着。 */
    public static boolean sent(Mob mob) {
        return HumanoidReactions.led(mob) || HumanoidTravels.travelling(mob);
    }

    /** 全服此刻还走在路上的来客。 */
    public static int walking() {
        return (int) WALKS.values().stream().filter(walk -> walk.phase == Phase.WALKING).count();
    }

    private static boolean fits(ServerPlayer player) {
        // 活着、能被找到（不是旁观）的玩家才有人来。
        return player.isAlive() && !player.isSpectator();
    }

    static void tick(MinecraftServer server) {
        settle(server);
        int now = server.getTickCount();
        if (now % STEP_TICKS != 0) {
            return;
        }
        adoptOrphans(server, now);
        for (Map.Entry<UUID, Walk> entry : Map.copyOf(WALKS).entrySet()) {
            step(server, entry.getKey(), entry.getValue(), now);
        }
    }

    private static void settle(MinecraftServer server) {
        // 走到站位的每刻都看：到了那一格、导航一停，村民大脑几刻内就会领他去别处闲逛，隔 STEP_TICKS 再看常常又走开了。
        // 长路原版一次只算一截，这一截走完当刻就接着派下一截：等到下一步再派，人会在半路停几刻。
        for (Map.Entry<UUID, Walk> entry : Map.copyOf(WALKS).entrySet()) {
            Walk walk = entry.getValue();
            if (walk.phase != Phase.WALKING) {
                continue;
            }
            ServerPlayer player = server.getPlayerList().getPlayer(walk.player);
            guest(server, entry.getKey(), walk).filter(guest -> player != null && player.level() == guest.level()
                    && fits(player)).ifPresent(guest -> {
                        if (walk.spot != null && remaining(guest, player, walk) <= walk.plan.stopWithin()) {
                            arrive(guest, player, walk);
                        } else if (guest.getNavigation().isDone()
                                && guest.position().distanceTo(walk.steeredAt) >= PROGRESS) {
                            // 原地没动过的不每刻重算：走不动的留给 step 按老节奏处理。
                            steer(guest, player, walk);
                        }
                    });
        }
    }

    private static Optional<Mob> guest(MinecraftServer server, UUID visit, Walk walk) {
        // 先认手上的引用；它已移除（卸载存盘、换了维度换了对象）再按 uuid 找，找到就换上新引用。
        if (!walk.guest.isRemoved()) {
            return walk.guest.isAlive() ? Optional.of(walk.guest) : Optional.empty();
        }
        Optional<Mob> found = CrisisRetreats.find(server, visit);
        found.ifPresent(mob -> walk.guest = mob);
        return found;
    }

    private static void step(MinecraftServer server, UUID visit, Walk walk, int now) {
        Optional<Mob> found = guest(server, visit, walk);
        if (found.isEmpty()) {
            // 死了、卸载了、撤走消失了：这次来访不再有人。
            WALKS.remove(visit);
            return;
        }
        if (walk.phase != Phase.WALKING) {
            return;
        }
        Mob guest = found.get();
        ServerPlayer player = server.getPlayerList().getPlayer(walk.player);
        if (player == null || player.level() != guest.level() || !fits(player)) {
            // 被找的人下线、换了世界、成了旁观：人还在半路，当场放弃，走远消失。
            fail(guest, visit, walk);
            return;
        }
        double distance = remaining(guest, player, walk);
        if (distance <= walk.plan.stopWithin()) {
            arrive(guest, player, walk);
            return;
        }
        if (now - walk.started >= walk.plan.timeoutTicks()) {
            LOGGER.info("来客 {} 走了 {} tick 还差 {} 格，放弃", visit, now - walk.started, Math.round(distance));
            fail(guest, visit, walk);
            return;
        }
        guest.setTarget(null);
        // 直线近了、或者剩下的路短了，都算在往前走：隔着院墙绕路时直线会越来越远，那不是走不动。
        double way = way(guest, player, walk);
        boolean nearer = distance < walk.best - PROGRESS;
        boolean shorter = way < walk.bestWay - PROGRESS;
        if (nearer || shorter) {
            walk.best = Math.min(walk.best, distance);
            walk.bestWay = Math.min(walk.bestWay, way);
            walk.movedAt = now;
            walk.deadEnds = 0;
        } else if (now - walk.movedAt >= STUCK_TICKS && stuck(guest, distance)) {
            if (hop(guest, player, walk, distance)) {
                walk.movedAt = now;
                walk.best = remaining(guest, player, walk);
                walk.bestWay = Double.MAX_VALUE;
                walk.deadEnds = 0;
            } else if (walk.spot != null) {
                walk.movedAt = now - STUCK_TICKS + RETRY_TICKS;
                walk.deadEnds = way == Double.MAX_VALUE ? walk.deadEnds + 1 : 0;
                if (walk.deadEnds >= DEAD_ENDS) {
                    LOGGER.info("来客 {} 没有路通到落脚点 {}（还差 {} 格），不等超时，放弃", visit,
                            walk.spot.toShortString(), Math.round(distance));
                    fail(guest, visit, walk);
                    return;
                }
            }
        }
        steer(guest, player, walk);
    }

    /** 沿眼下这条路走到目的地还有几格；没有路、路不通、或者路不是去目的地的，给最大值。 */
    private static double way(Mob guest, ServerPlayer player, Walk walk) {
        var path = guest.getNavigation().getPath();
        if (path == null || path.isDone() || !path.canReach()
                || Vec3.atBottomCenterOf(path.getTarget()).distanceTo(around(player, walk.spot))
                        > walk.plan.stopWithin() + 1) {
            return Double.MAX_VALUE;
        }
        double length = 0;
        Vec3 from = guest.position();
        for (int i = path.getNextNodeIndex(); i < path.getNodeCount(); i++) {
            Vec3 node = Vec3.atBottomCenterOf(path.getNodePos(i));
            length += from.distanceTo(node);
            from = node;
        }
        return length;
    }

    /** 离目的地还有几格：走到落脚点的量到那一格正中，走到玩家身边的量到玩家。 */
    private static double remaining(Mob guest, ServerPlayer player, Walk walk) {
        return walk.spot == null ? guest.distanceTo(player)
                : guest.position().distanceTo(Vec3.atBottomCenterOf(walk.spot));
    }

    /** 生成点、挪步点围着谁取：走到玩家身边的围着玩家，走到落脚点的围着那一点。 */
    private static Vec3 around(ServerPlayer player, BlockPos spot) {
        return spot == null ? player.position() : Vec3.atBottomCenterOf(spot);
    }

    private static void arrive(Mob guest, ServerPlayer player, Walk walk) {
        // 停下，转向玩家，关掉 AI 交给发起方。
        walk.phase = Phase.ARRIVED;
        guest.removeTag(WALKER_TAG);
        settle(guest, walk);
        if (guest.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            guest.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        }
        if (walk.spot != null) {
            // 走到落脚点的贴到那一格正中：剩下不到一格，看着是站定时挪了半步。
            Vec3 center = Vec3.atBottomCenterOf(walk.spot);
            if (guest.level().noCollision(guest, guest.getBoundingBox().move(center.subtract(guest.position())))) {
                guest.setPos(center);
            }
        }
        face(guest, player);
        HumanoidVisitors.halt(guest);
    }

    private static void fail(Mob guest, UUID visit, Walk walk) {
        // 转成撤走：背离玩家走远，48 格内没人看得见满 3 秒才消失。
        walk.phase = Phase.FAILED;
        guest.removeTag(WALKER_TAG);
        settle(guest, walk);
        HumanoidVisitors.withdraw(guest, walk.player);
        LOGGER.info("来客 {} 没走到，转成撤走", visit);
    }

    private static void settle(Mob guest, Walk walk) {
        // 不再赶路了：路长上限收回到跟踪距离，往后寻路不多花。
        if (walk.spot != null) {
            guest.getNavigation().setRequiredPathLength((float) guest.getAttributeValue(Attributes.FOLLOW_RANGE));
        }
    }

    static void face(Mob guest, LivingEntity target) {
        // 关 AI 以前直接把身子和头转过去，关了以后看向控制不再转。
        Vec3 delta = target.position().subtract(guest.position());
        float yaw = (float) (Mth.atan2(delta.z, delta.x) * Mth.RAD_TO_DEG) - 90.0F;
        guest.setYRot(yaw);
        guest.setYHeadRot(yaw);
        guest.setYBodyRot(yaw);
    }

    private static void steer(Mob guest, ServerPlayer player, Walk walk) {
        // 有大脑走路记忆的（村民这类）同时写走路目标，免得大脑把导航改回去；其余直接走原版导航。
        walk.steeredAt = guest.position();
        BlockPos target = walk.spot == null ? player.blockPosition() : walk.spot;
        if (guest.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            guest.getBrain().setMemory(MemoryModuleType.WALK_TARGET,
                    new WalkTarget(target, (float) HumanoidVisitors.pace(guest), walk.spot == null ? 1 : 0));
        }
        if (walk.spot == null) {
            guest.getNavigation().moveTo(player, HumanoidVisitors.pace(guest));
        } else {
            // 走到那一格为止（差 0 格）：不写差几格时原版走到相邻一格就停，永远到不了 stopWithin 以内。
            guest.getNavigation().moveTo(walk.spot.getX() + 0.5, walk.spot.getY(), walk.spot.getZ() + 0.5, 0,
                    HumanoidVisitors.pace(guest));
        }
    }

    private static boolean closesIn(Mob guest, ServerPlayer player, BlockPos spot) {
        if (spot != null) {
            guest.setOnGround(true);
            var path = guest.getNavigation().createPath(spot, 0);
            return path != null && path.canReach();
        }
        // 原版导航能找出一条路：走得到玩家身边，或者路的尽头离玩家不到起点的一半（剩下的边走边算）。
        // 刚生成的还没走过一刻，不算着地，原版地面导航对不着地的一律不寻路；落脚点本来就是实心地面，先记成着地。
        guest.setOnGround(true);
        var path = guest.getNavigation().createPath(player, 1);
        if (path == null || path.getEndNode() == null) {
            return false;
        }
        return path.canReach() || Vec3.atBottomCenterOf(path.getEndNode().asBlockPos()).distanceTo(player.position())
                <= guest.distanceTo(player) / 2;
    }

    /** 走不到时记下路断在哪：终点、节点数、终点离目标多远，没有路就说没有。 */
    private static String pathEnd(Mob guest, BlockPos spot) {
        var path = guest.getNavigation().getPath();
        if (spot != null) {
            path = guest.getNavigation().createPath(spot, 0);
        }
        if (path == null || path.getEndNode() == null) {
            return "无路（着地 " + guest.onGround() + "，寻路范围 " + Math.round(guest.getAttributeValue(Attributes.FOLLOW_RANGE))
                    + "）";
        }
        var end = path.getEndNode().asBlockPos();
        return "路止于 " + end.toShortString() + "，" + path.getNodeCount() + " 节"
                + (spot == null ? "" : "，离落脚点 " + Math.round(Math.sqrt(end.distSqr(spot))) + " 格");
    }

    private static boolean stuck(Mob guest, double distance) {
        // 卡住时记一笔：实体刻有没有在推进、导航有没有路，便于查是地形问题还是区块没在跑。
        var navigation = guest.getNavigation();
        LOGGER.info("来客 {} 在 {}（{} 格外）走不动：实体刻 {}，着地 {}，导航{}", guest.getUUID(),
                guest.blockPosition().toShortString(), Math.round(distance),
                ((ServerLevel) guest.level()).isPositionEntityTicking(guest.blockPosition()), guest.onGround(),
                navigation.isDone() ? "已停" : "有路（" + navigation.getPath().getNodeCount() + " 节，下一节 "
                        + navigation.getPath().getNextNodePos().toShortString() + "）");
        return true;
    }

    private static boolean hop(Mob guest, ServerPlayer player, Walk walk, double distance) {
        // 卡住了：只在谁也看不见它时，往近处的、同样谁也看不见的落脚点挪一段；挪不了就接着走。
        if (!unwatched(guest.level(), guest.position(), walk.plan.farthest())) {
            return false;
        }
        // 落在实体不跑的区块里（玩家模拟距离边上）的原地永远走不动：往近处任一处实体在跑的落脚点挪，不要求挪多远。
        boolean frozen = !((ServerLevel) guest.level()).isPositionEntityTicking(guest.blockPosition());
        double nearest = frozen ? walk.plan.stopWithin() + 1 : walk.plan.stopWithin() + HOP_NEAREST_MARGIN;
        double farthest = frozen ? distance : distance - HOP_MIN_GAIN;
        if (farthest <= nearest) {
            return false;
        }
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        Vec3 before = guest.position();
        int tried = 0;
        for (int attempt = 0; attempt < SPOT_TRIES && tried < SPAWN_TRIES; attempt++) {
            Optional<BlockPos> spot = candidate(player, around(player, walk.spot), nearest, farthest, random);
            if (spot.isPresent()) {
                Vec3 to = Vec3.atBottomCenterOf(spot.get());
                guest.getNavigation().stop();
                guest.teleportTo(to.x, to.y, to.z);
                // 走到落脚点的：挪过去要有路通到那一格，不然只是换个地方接着卡（隔墙、院里、屋顶上）。
                if (walk.spot != null && !closesIn(guest, player, walk.spot)) {
                    tried++;
                    guest.teleportTo(before.x, before.y, before.z);
                    continue;
                }
                LOGGER.info("来客 {} 卡在 {} 格外，没人看见时挪到 {}", guest.getUUID(), Math.round(distance), spot.get());
                return true;
            }
        }
        return false;
    }

    static Optional<BlockPos> candidate(ServerPlayer player, double nearest, double farthest,
                                        RandomGenerator random) {
        return candidate(player, player.position(), nearest, farthest, random);
    }

    private static Optional<BlockPos> candidate(ServerPlayer player, Vec3 center, double nearest, double farthest,
                                                RandomGenerator random) {
        // 围着中心的环上随机一列：区块已加载且实体在跑、地表站得住、不在悬崖边、和中心高差不大、所有玩家都看不见。
        ServerLevel level = player.level();
        double angle = random.nextDouble() * Math.PI * 2;
        double distance = nearest + random.nextDouble() * (farthest - nearest);
        BlockPos column = BlockPos.containing(center.x + Math.cos(angle) * distance, center.y,
                center.z + Math.sin(angle) * distance);
        // 实体得在跑：方块加载了、实体不跑的区块（模拟距离以外）里生成的人一步也走不了。
        if (!level.isLoaded(column) || !level.isPositionEntityTicking(column)) {
            return Optional.empty();
        }
        BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
        if (!CrisisArrivals.standable(level, ground) || Math.abs(ground.getY() - Mth.floor(center.y)) > MAX_RISE
                || cliff(level, ground) || !unwatched(level, Vec3.atBottomCenterOf(ground), farthest)) {
            return Optional.empty();
        }
        return Optional.of(ground);
    }

    static boolean cliff(ServerLevel level, BlockPos ground) {
        // 四邻有一边往下空了 3 格以上就是悬崖边。
        for (Direction side : Direction.Plane.HORIZONTAL) {
            BlockPos next = ground.relative(side);
            int drop = 0;
            while (drop <= CLIFF_DROP && level.getBlockState(next.below(drop + 1)).getCollisionShape(level,
                    next.below(drop + 1)).isEmpty()) {
                drop++;
            }
            if (drop > CLIFF_DROP) {
                return true;
            }
        }
        return false;
    }

    static boolean unwatched(net.minecraft.world.level.Level level, Vec3 feet, double range) {
        // 一定距离内没有哪名玩家（旁观的不算）看得见这一处：在他身后半边，或者视线被方块挡住。
        Vec3 head = feet.add(0, HEAD_HEIGHT, 0);
        double reach = range + WATCH_MARGIN;
        for (Player player : level.players()) {
            if (player.isSpectator() || player.position().distanceTo(feet) > reach) {
                continue;
            }
            if (sees(player, head) || sees(player, feet.add(0, 0.2, 0))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sees(Player player, Vec3 point) {
        Vec3 eye = player.getEyePosition();
        if (player.getViewVector(1).dot(point.subtract(eye)) < 0) {
            return false;
        }
        var sight = new ClipContext(eye, point, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, player);
        return player.level().clip(sight).getType() == HitResult.Type.MISS;
    }

    static void reach(Mob guest, double farthest) {
        // 寻路能算到整段路程以外。
        var follow = guest.getAttribute(Attributes.FOLLOW_RANGE);
        if (follow != null) {
            follow.setBaseValue(Math.max(follow.getBaseValue(), farthest + WATCH_MARGIN));
        }
        shunEaves(guest);
    }

    /** 活板门檐下每走一格多算这么多格路：绕一圈走得到就绕，只有这一条路时照样走。 */
    private static final float EAVES_COST = 32;

    static void shunEaves(Mob guest) {
        // 原版把活板门那一格当成随便走，摊棚拿它搭檐、檐下是柜台时，寻路就领人翻柜台；
        // 檐下净高不到 1.95 格，身子过不去，人在柜台前一直跳到超时（鬼市药摊，12-20）。
        guest.setPathfindingMalus(PathType.TRAPDOOR, EAVES_COST);
    }

    private static void left(ServerPlayer player) {
        // 被找的人下线：还在路上的来客当场清走（和招敌下线清人一样）。
        // 用手上的引用清：实体分区还不可访问时按 uuid 查不到，清不掉就成了孤儿。
        for (Map.Entry<UUID, Walk> entry : Map.copyOf(WALKS).entrySet()) {
            Walk walk = entry.getValue();
            if (walk.player.equals(player.getUUID()) && walk.phase == Phase.WALKING) {
                guest(player.level().getServer(), entry.getKey(), walk).ifPresent(Entity::discard);
                WALKS.remove(entry.getKey());
            }
        }
    }

    private static void adoptOrphans(MinecraftServer server, int now) {
        // 重进服或区块重新加载进来、却没有人认领的走路来客：转成撤走，走远没人看见再消失。
        for (Map.Entry<UUID, Integer> entry : Map.copyOf(ORPHANS).entrySet()) {
            ORPHANS.remove(entry.getKey());
            if (WALKS.containsKey(entry.getKey())) {
                continue;
            }
            CrisisRetreats.find(server, entry.getKey()).ifPresent(guest -> {
                guest.removeTag(WALKER_TAG);
                Player nearest = guest.level().getNearestPlayer(guest, -1);
                HumanoidVisitors.withdraw(guest, nearest == null ? guest.getUUID() : nearest.getUUID());
                LOGGER.info("没人认领的走路来客 {} 转成撤走", guest.getUUID());
            });
        }
    }
}
