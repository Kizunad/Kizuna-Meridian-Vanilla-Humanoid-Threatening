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
    /** 全服同时走在路上的来客上限。 */
    public static final int MAX_WALKING = 4;
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/approach");
    private static final int STEP_TICKS = 10;
    private static final int SPOT_TRIES = 16;
    private static final int SPAWN_TRIES = 3;
    private static final int MAX_RISE = 6;
    private static final int CLIFF_DROP = 3;
    private static final double HEAD_HEIGHT = 1.6;
    private static final double WATCH_MARGIN = 16;
    private static final double SPEED = 1.0;
    private static final double PROGRESS = 1.0;
    private static final int STUCK_TICKS = 100;
    private static final double HOP_MIN_GAIN = 8;
    private static final double HOP_NEAREST_MARGIN = 12;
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
        private final int started;
        // 手上直接拿着来客：区块方块已加载、实体分区还不可访问时，按 uuid 查不到它，引用照样能用。
        private Mob guest;
        private Phase phase = Phase.WALKING;
        private double best = Double.MAX_VALUE;
        private int movedAt;

        private Walk(UUID player, Plan plan, int started, Mob guest) {
            this.player = player;
            this.plan = plan;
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
        for (int attempt = 0; attempt < SPOT_TRIES && spawned < SPAWN_TRIES; attempt++) {
            Optional<BlockPos> spot = candidate(player, plan.nearest(), plan.farthest(), random);
            if (spot.isEmpty()) {
                continue;
            }
            Optional<T> arrived = HumanoidVisitors.arrive(level, spot.get(), visit, name, form);
            if (arrived.isEmpty()) {
                continue;
            }
            spawned++;
            T guest = arrived.get();
            reach(guest, plan.farthest());
            guest.setNoAi(false /* noAi */);
            // 落在实体分区还不可访问的区块里（方块已加载、实体还没挂上）的不要：既走不动，日后撤走按 uuid 也找不到它。
            if (level.getEntity(visit) != guest || !closesIn(guest, player)) {
                guest.discard();
                continue;
            }
            guest.addTag(WALKER_TAG);
            Walk walk = new Walk(player.getUUID(), plan, level.getServer().getTickCount(), guest);
            walk.best = guest.distanceTo(player);
            WALKS.put(visit, walk);
            steer(guest, player);
            LOGGER.info("来客 {} 从 {} 走向玩家 {}（{} 格）", visit, spot.get(), player.getScoreboardName(),
                    Math.round(walk.best));
            return Optional.of(guest);
        }
        return Optional.empty();
    }

    /** 这次来访走到哪一步；没在走、或已经消失了为空。 */
    public static Optional<Phase> phase(UUID visit) {
        return Optional.ofNullable(WALKS.get(visit)).map(walk -> walk.phase);
    }

    /** 发起方接管以后放掉这次来访的记录（不动实体）。 */
    public static void release(UUID visit) {
        WALKS.remove(visit);
    }

    /** 这一个是不是正走在来的路上。 */
    public static boolean onTheWay(Mob mob) {
        Walk walk = WALKS.get(mob.getUUID());
        return walk != null && walk.phase == Phase.WALKING;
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
        int now = server.getTickCount();
        if (now % STEP_TICKS != 0) {
            return;
        }
        adoptOrphans(server, now);
        for (Map.Entry<UUID, Walk> entry : Map.copyOf(WALKS).entrySet()) {
            step(server, entry.getKey(), entry.getValue(), now);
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
        double distance = guest.distanceTo(player);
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
        if (distance < walk.best - PROGRESS) {
            walk.best = distance;
            walk.movedAt = now;
        } else if (now - walk.movedAt >= STUCK_TICKS && stuck(guest, distance) && hop(guest, player, walk, distance)) {
            walk.movedAt = now;
            walk.best = guest.distanceTo(player);
        }
        steer(guest, player);
    }

    private static void arrive(Mob guest, ServerPlayer player, Walk walk) {
        // 停下，转向玩家，关掉 AI 交给发起方。
        walk.phase = Phase.ARRIVED;
        guest.removeTag(WALKER_TAG);
        guest.getNavigation().stop();
        if (guest.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            guest.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        }
        face(guest, player);
        guest.setNoAi(true /* noAi */);
    }

    private static void fail(Mob guest, UUID visit, Walk walk) {
        // 转成撤走：背离玩家走远，48 格内没人看得见满 3 秒才消失。
        walk.phase = Phase.FAILED;
        guest.removeTag(WALKER_TAG);
        HumanoidVisitors.withdraw(guest, walk.player);
        LOGGER.info("来客 {} 没走到，转成撤走", visit);
    }

    static void face(Mob guest, LivingEntity target) {
        // 关 AI 以前直接把身子和头转过去，关了以后看向控制不再转。
        Vec3 delta = target.position().subtract(guest.position());
        float yaw = (float) (Mth.atan2(delta.z, delta.x) * Mth.RAD_TO_DEG) - 90.0F;
        guest.setYRot(yaw);
        guest.setYHeadRot(yaw);
        guest.setYBodyRot(yaw);
    }

    private static void steer(Mob guest, ServerPlayer player) {
        // 有大脑走路记忆的（村民这类）同时写走路目标，免得大脑把导航改回去；其余直接走原版导航。
        if (guest.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            guest.getBrain().setMemory(MemoryModuleType.WALK_TARGET,
                    new WalkTarget(player.blockPosition(), (float) SPEED, 1));
        }
        guest.getNavigation().moveTo(player, SPEED);
    }

    private static boolean closesIn(Mob guest, ServerPlayer player) {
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

    private static boolean stuck(Mob guest, double distance) {
        // 卡住时记一笔：实体刻有没有在推进、导航有没有路，便于查是地形问题还是区块没在跑。
        var navigation = guest.getNavigation();
        LOGGER.info("来客 {} 在 {} 格外走不动：实体刻 {}，着地 {}，导航{}", guest.getUUID(), Math.round(distance),
                ((ServerLevel) guest.level()).isPositionEntityTicking(guest.blockPosition()), guest.onGround(),
                navigation.isDone() ? "已停" : "有路（" + navigation.getPath().getNodeCount() + " 节）");
        return true;
    }

    private static boolean hop(Mob guest, ServerPlayer player, Walk walk, double distance) {
        // 卡住了：只在谁也看不见它时，往近处的、同样谁也看不见的落脚点挪一段；挪不了就接着走。
        if (!unwatched(guest.level(), guest.position(), walk.plan.farthest())) {
            return false;
        }
        double nearest = walk.plan.stopWithin() + HOP_NEAREST_MARGIN;
        double farthest = distance - HOP_MIN_GAIN;
        if (farthest <= nearest) {
            return false;
        }
        RandomGenerator random = RandomGenerator.of("L64X128MixRandom");
        for (int attempt = 0; attempt < SPOT_TRIES; attempt++) {
            Optional<BlockPos> spot = candidate(player, nearest, farthest, random);
            if (spot.isPresent()) {
                Vec3 to = Vec3.atBottomCenterOf(spot.get());
                guest.getNavigation().stop();
                guest.teleportTo(to.x, to.y, to.z);
                LOGGER.info("来客 {} 卡在 {} 格外，没人看见时挪到 {}", guest.getUUID(), Math.round(distance), spot.get());
                return true;
            }
        }
        return false;
    }

    static Optional<BlockPos> candidate(ServerPlayer player, double nearest, double farthest,
                                        RandomGenerator random) {
        // 环上随机一列：区块已加载、地表站得住、不在悬崖边、和玩家高差不大、所有玩家都看不见。
        ServerLevel level = player.level();
        double angle = random.nextDouble() * Math.PI * 2;
        double distance = nearest + random.nextDouble() * (farthest - nearest);
        BlockPos column = BlockPos.containing(player.getX() + Math.cos(angle) * distance, player.getY(),
                player.getZ() + Math.sin(angle) * distance);
        if (!level.isLoaded(column)) {
            return Optional.empty();
        }
        BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
        if (!CrisisArrivals.standable(level, ground) || Math.abs(ground.getY() - player.getBlockY()) > MAX_RISE
                || cliff(level, ground) || !unwatched(level, Vec3.atBottomCenterOf(ground), farthest)) {
            return Optional.empty();
        }
        return Optional.of(ground);
    }

    private static boolean cliff(ServerLevel level, BlockPos ground) {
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

    private static void reach(Mob guest, double farthest) {
        // 寻路能算到整段路程以外。
        var follow = guest.getAttribute(Attributes.FOLLOW_RANGE);
        if (follow != null) {
            follow.setBaseValue(Math.max(follow.getBaseValue(), farthest + WATCH_MARGIN));
        }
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
