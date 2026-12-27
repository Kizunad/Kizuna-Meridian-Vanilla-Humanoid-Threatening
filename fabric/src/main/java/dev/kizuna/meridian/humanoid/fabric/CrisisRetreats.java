package dev.kizuna.meridian.humanoid.fabric;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.util.LandRandomPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一场了结后来人怎么走：不再盯人，往离最近的玩家远的方向走，走够 3 秒、48 格内没有玩家看得见就消失。
 * 打了标签、却既不在盯人也不在撤的（崩服、停服前没收拾掉的）一加载进来就清走。
 */
final class CrisisRetreats {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/crisis");
    static final int MIN_TICKS = 60;
    /** 每隔这么多刻看一眼跟前有没有关着的门；门在这么近（格）以内才够得着推。 */
    private static final int DOOR_TICKS = 5;
    private static final double DOOR_REACH = 2;
    private static final double WATCHED_WITHIN = 48;
    /** 撤了这么久（刻）还被人盯着：离所有玩家都在 {@link #FOLLOWED_GAP} 格外就不管看不看得见，消失。 */
    static final int FOLLOWED_TICKS = 1200;
    static final double FOLLOWED_GAP = 16;
    /**
     * 没人看得见也要离所有玩家这么远才消失：躲在摊棚后、墙后的人看不见，却就在几步外，
     * 转过去一看人没了就是原地消失（orch 12-18：要走远到视线外再移除）。
     */
    static final double GONE_GAP = 16;
    /** 看不见、离人也够远了，还得是自己从开始撤的地方走出这么远才消失：站在棚后一步没挪的不算走了。 */
    static final double GONE_WALK = 8;
    /** 每位撤走的人开始撤时（walk 第一次见到）站在哪。 */
    private static final Map<UUID, Vec3> ORIGINS = new HashMap<>();
    /**
     * 撤了这么久（刻）不再等它走远：只要那一刻没人看得见就消失；有人看着就接着等（orch 12-18：
     * 走不出去、寻路一直回空的人也不许当着人原地没了）。
     */
    static final int LAST_TICKS = 3600;
    private static final double STRIDE = 16;
    private static final List<Orphan> ORPHANS = new ArrayList<>();

    /** 加载进来、没人认领的来人：在哪个世界、是哪一个。 */
    private record Orphan(ServerLevel level, UUID entity) { }

    private CrisisRetreats() {
        // 只有静态做法和待清的孤儿表，服务端主线程读写。
    }

    static void loaded(Entity entity, ServerLevel level) {
        // 加载回调里不能删实体，先记下，下一刻再看；刚现身的来人这时还没登记，下一刻就登记上了，不会误删。
        if (entity instanceof Mob mob && mob.entityTags().contains(CrisisArrivals.RAIDER_TAG)
                && !CrisisRaiders.sent(mob)) {
            ORPHANS.add(new Orphan(level, mob.getUUID()));
        }
    }

    static void tick(MinecraftServer server) {
        // 每 tick 清一次上一刻记下的孤儿；撤走的每 20 tick 走一步。
        sweep();
        if (server.getTickCount() % CrisisEngine.STEP_TICKS == 0) {
            walk(server);
        }
        land(server);
        if (server.getTickCount() % DOOR_TICKS == 0) {
            CrisisRaiders.retreats().keySet().forEach(id -> find(server, id).ifPresent(CrisisRetreats::pushDoor));
        }
    }

    /**
     * 路上下一步是关着的木门、人已经到了跟前，就自己推开。原版村民开门看的是大脑里记的那条路，撤走、逃跑每 20 刻换一条，
     * 两个人又挤在门口时常常对不上，人就贴着门站着出不去。只推开，不管关：原版照样会随手带上。
     */
    static void pushDoor(Mob mob) {
        Path path = mob.getNavigation().getPath();
        if (path == null || path.isDone()) {
            return;
        }
        int next = path.getNextNodeIndex();
        for (int i = next; i < Math.min(next + 2, path.getNodeCount()); i++) {
            BlockPos at = path.getNodePos(i);
            var state = mob.level().getBlockState(at);
            if (state.getBlock() instanceof DoorBlock door && DoorBlock.isWoodenDoor(state) && !door.isOpen(state)
                    && at.closerToCenterThan(mob.position(), DOOR_REACH)) {
                door.setOpen(mob, mob.level(), state, at, true /* open */);
            }
        }
    }

    /** 该换步时正被打得离地的人：落地那一刻补走这一步。 */
    private static void land(MinecraftServer server) {
        AIRBORNE.retainAll(CrisisRaiders.retreats().keySet());
        for (UUID id : List.copyOf(AIRBORNE)) {
            Optional<Mob> found = find(server, id);
            if (found.isEmpty()) {
                AIRBORNE.remove(id);
            } else if (!airborne(found.get())) {
                away(found.get(), pace(found.get(), CrisisRaiders.retreats().get(id)));
            }
        }
    }

    /** 走地面的人悬在空中时原版不寻路，一律回空：那不是无路可走。 */
    private static boolean airborne(Mob mob) {
        return mob.getNavigation() instanceof GroundPathNavigation && !mob.onGround() && !mob.isInLiquid()
                && !mob.isPassenger() && !mob.isNoGravity();
    }

    private static double pace(Mob mob, CrisisRaiders.Retreat retreat) {
        return retreat.fleeing() ? HumanoidVisitors.fleePace(mob) : HumanoidVisitors.pace(mob);
    }

    private static void sweep() {
        // 此刻还在、还是没人认领的就清走。
        List<Orphan> due = List.copyOf(ORPHANS);
        ORPHANS.clear();
        for (Orphan orphan : due) {
            if (orphan.level().getEntity(orphan.entity()) instanceof Mob mob && !CrisisRaiders.sent(mob)) {
                LOGGER.info("清走没人认领的招敌来人 {} {}", mob.getType(), mob.getUUID());
                mob.discard();
            }
        }
    }

    private static void walk(MinecraftServer server) {
        // 已经不在了（死了、卸载了）的放掉，卸载的以后加载进来按孤儿清；撤够了又没人看得见的消失；其余接着走远。
        int now = server.getTickCount();
        // 别处收掉的撤走（重新惹恼、剧情接手）不经过这里，走过的记录跟着清，免得下回撤走时拿旧位置误判没挪窝。
        LAST_STEPS.keySet().retainAll(CrisisRaiders.retreats().keySet());
        BLOCKED.keySet().retainAll(CrisisRaiders.retreats().keySet());
        ORIGINS.keySet().retainAll(CrisisRaiders.retreats().keySet());
        for (Map.Entry<UUID, CrisisRaiders.Retreat> entry : CrisisRaiders.retreats().entrySet()) {
            Optional<Mob> found = find(server, entry.getKey());
            if (found.isEmpty()) {
                CrisisRaiders.dismiss(entry.getKey());
                forget(entry.getKey());
                continue;
            }
            Mob mob = found.get();
            int age = now - entry.getValue().since();
            Vec3 origin = ORIGINS.computeIfAbsent(entry.getKey(), id -> mob.position());
            if (age >= MIN_TICKS && (gone(mob, origin)
                    || age >= FOLLOWED_TICKS && clear(mob, FOLLOWED_GAP) || age >= LAST_TICKS && unwatched(mob))) {
                // 平常走远到没人看见才消失（只是被挡住、人还在几步外的不算，一步没挪的也不算）；被人一路跟着盯着的，走了一阵后离所有人都有一段距离就消失，
                // 再久也不留（orch 12-16：不许被跟着就永远不消失、实体越攒越多）；到了最后期限也要等没人看得见的那一刻。
                mob.discard();
                CrisisRaiders.dismiss(entry.getKey());
                forget(entry.getKey());
                continue;
            }
            away(mob, pace(mob, entry.getValue()));
        }
    }

    static Optional<Mob> find(MinecraftServer server, UUID id) {
        // 招敌管着的只有几个，挨个世界找活着的。
        for (ServerLevel level : server.getAllLevels()) {
            if (level.getEntity(id) instanceof Mob mob && mob.isAlive()) {
                return Optional.of(mob);
            }
        }
        return Optional.empty();
    }

    /**
     * 算不算已经走了：离所有玩家都出了「看得见」的范围；或者没人看得见、离所有人 {@link #GONE_GAP} 格外、
     * 自己也从开始撤的地方走出了 {@link #GONE_WALK} 格（orch 12-18：走远到视线外再移除，不许原地消失）。
     */
    static boolean gone(Mob mob, Vec3 origin) {
        return clear(mob, WATCHED_WITHIN)
                || unwatched(mob) && clear(mob, GONE_GAP) && mob.position().distanceTo(origin) >= GONE_WALK;
    }

    static boolean unwatched(Mob mob) {
        // 48 格内没有哪名玩家（旁观的不算）看得见它。
        return mob.level().players().stream().noneMatch(player -> !player.isSpectator()
                && player.distanceTo(mob) <= WATCHED_WITHIN && player.hasLineOfSight(mob));
    }

    private static boolean clear(Mob mob, double gap) {
        // 所有玩家（旁观的不算）都离它 gap 格以外。
        return mob.level().players().stream().noneMatch(player -> !player.isSpectator()
                && player.distanceTo(mob) <= gap);
    }

    private static void away(Mob mob, double pace) {
        // 不打人；最近的玩家在 48 格内就朝背离他的方向走一段，没有就站着等消失。
        mob.setTarget(null);
        HumanoidApproaches.shunEaves(mob);
        if (airborne(mob)) {
            // 挨打腾空时换步：留着手里的路，落地再选。照走下去会当成无路可走，把路清掉、原地站满下一个 20 刻。
            AIRBORNE.add(mob.getUUID());
            return;
        }
        AIRBORNE.remove(mob.getUUID());
        Player nearest = mob.level().getNearestPlayer(mob, WATCHED_WITHIN);
        if (nearest == null) {
            return;
        }
        Vec3 away = mob.position().subtract(nearest.position()).multiply(1, 0, 1);
        Vec3 heading = away.lengthSqr() < 1e-6 ? mob.getLookAngle().multiply(-1, 0, -1) : away.normalize();
        // 正背着玩家那一路常常被墙挡住（摊棚、柜台、屋里）：寻路只回一个原地的点，人就贴着墙站着不动。
        // 依次试偏开的方向，取走得到、走完离玩家最远的一条；哪条都比原地近，就照正背向走（至少不往玩家跟前去）。
        double here = mob.position().distanceTo(nearest.position());
        List<Vec3> blocked = stalled(mob);
        Path best = null;
        double bestGap = here + MIN_GAIN;
        for (double turn : TURNS) {
            Vec3 goal = mob.position().add(heading.yRot((float) Math.toRadians(turn)).scale(STRIDE));
            Path path = mob.getNavigation().createPath(BlockPos.containing(goal), 1);
            if (path == null || path.getNodeCount() < 2) {
                continue;
            }
            double gap = Vec3.atBottomCenterOf(path.getEndNode().asBlockPos()).distanceTo(nearest.position());
            if (gap > bestGap && !blocked(blocked, path)) {
                best = path;
                bestGap = gap;
            }
        }
        if (best == null && mob instanceof PathfinderMob walker) {
            // 八个方向都走不开（棚子三面围着、只有朝玩家那面开口）：照原版受惊逃开的取点法，
            // 在背离玩家的一侧随机找几处走得到的落脚点，绕出去也行，只要走完比现在远。
            for (int attempt = 0; attempt < SPOT_TRIES; attempt++) {
                Vec3 spot = LandRandomPos.getPosAway(walker, (int) STRIDE, SPOT_HEIGHT, nearest.position());
                if (spot == null) {
                    continue;
                }
                Path path = mob.getNavigation().createPath(BlockPos.containing(spot), 1);
                if (path == null || path.getNodeCount() < 2) {
                    continue;
                }
                double gap = Vec3.atBottomCenterOf(path.getEndNode().asBlockPos()).distanceTo(nearest.position());
                if (gap > bestGap && !blocked(blocked, path)) {
                    best = path;
                    bestGap = gap;
                }
            }
        }
        if (best != null) {
            remember(mob, Vec3.atBottomCenterOf(best.getTarget()), pace);
            LAST_STEPS.put(mob.getUUID(), new Step(mob.position(), Vec3.atBottomCenterOf(best.getEndNode().asBlockPos())));
            mob.getNavigation().moveTo(best, pace);
            return;
        }
        Vec3 goal = mob.position().add(heading.scale(STRIDE));
        if (STUCK_LOGGED.add(mob.getUUID())) {
            // 每位撤走的只记一回，便于查是哪一步走不开（着地、卡在方块里、寻路回几个节点）。
            Path straight = mob.getNavigation().createPath(BlockPos.containing(goal), 1);
            LOGGER.info("撤走的 {} 在 {} 找不到走得开的路：离玩家 {} 格，着地 {}，卡在方块里 {}，正背向寻路 {}",
                    mob.getUUID(), mob.blockPosition(), String.format("%.1f", here), mob.onGround(), mob.isInWall(),
                    straight == null ? "无" : straight.getNodeCount() + " 节");
        }
        LAST_STEPS.remove(mob.getUUID());
        mob.getNavigation().moveTo(goal.x, goal.y, goal.z, pace);
    }

    /**
     * 上一步选的路走了一步（{@link CrisisEngine#STEP_TICKS} 刻）还几乎没挪窝，就把那条路的终点记成走不通，返回这位记下的全部。
     * 寻路算得出、身子却过不去的路（摊棚柜台、矮檐下的台面：原地起跳够不上）每步都会被重新选中，人就贴着柜台一直跳；
     * 记下以后下一步换一条（横着绕出棚再走远）。
     */
    private static List<Vec3> stalled(Mob mob) {
        UUID id = mob.getUUID();
        Step last = LAST_STEPS.get(id);
        // 悬着（无重力）、骑着东西的不是路走不通，不记。
        if (last != null && !mob.isNoGravity() && !mob.isPassenger()
                && mob.position().distanceTo(last.from()) < STALLED) {
            List<Vec3> ends = BLOCKED.computeIfAbsent(id, key -> new ArrayList<>());
            if (ends.size() >= BLOCKED_KEPT) {
                ends.removeFirst();
            }
            ends.add(last.end());
            LOGGER.info("撤走的 {} 在 {} 一步没挪开，换路（记下走不通的终点 {}）", id, mob.blockPosition(),
                    BlockPos.containing(last.end()).toShortString());
        }
        return BLOCKED.getOrDefault(id, List.of());
    }

    private static boolean blocked(List<Vec3> ends, Path path) {
        Vec3 end = Vec3.atBottomCenterOf(path.getEndNode().asBlockPos());
        return ends.stream().anyMatch(dead -> dead.distanceTo(end) < BLOCKED_NEAR);
    }

    private static void forget(UUID id) {
        AIRBORNE.remove(id);
        ORIGINS.remove(id);
        STUCK_LOGGED.remove(id);
        LAST_STEPS.remove(id);
        BLOCKED.remove(id);
    }

    /** 上一步从哪儿出发、选的路终点在哪。 */
    private record Step(Vec3 from, Vec3 end) { }

    private static final java.util.Set<UUID> AIRBORNE = new java.util.HashSet<>();
    private static final Map<UUID, Step> LAST_STEPS = new HashMap<>();
    private static final Map<UUID, List<Vec3>> BLOCKED = new HashMap<>();
    /** 一步（20 刻）挪不到这么远（格）算没走动：逃跑的步速一步少说走两三格。 */
    private static final double STALLED = 0.5;
    /** 终点离记下的走不通终点这么近（格）就当同一条路。 */
    private static final double BLOCKED_NEAR = 3;
    /** 每位最多记几个走不通的终点，旧的先丢。 */
    private static final int BLOCKED_KEPT = 8;

    private static void remember(Mob mob, Vec3 target, double pace) {
        // 靠大脑走路的（村民一类）同时写走路记忆，免得原版的走路任务把导航改回去。
        if (mob.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            mob.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(target, (float) pace, 1));
        }
    }

    /** 方向都走不开时随机找落脚点的次数、上下浮动格数。 */
    private static final int SPOT_TRIES = 6;
    private static final int SPOT_HEIGHT = 7;
    /** 已经记过「走不开」的撤走者，每位只记一回。 */
    private static final java.util.Set<UUID> STUCK_LOGGED = new java.util.HashSet<>();

    /** 背向玩家依次偏开的角度（度）：正背向优先，再左右各偏 45、90、135。 */
    private static final double[] TURNS = {0, 45, -45, 90, -90, 135, -135};
    /** 一条退路走完至少要比现在离玩家远这么多（格）才算走得开。 */
    private static final double MIN_GAIN = 2;

    static void clear() {
        // 停服时清空待清表。
        ORPHANS.clear();
        STUCK_LOGGED.clear();
        AIRBORNE.clear();
        LAST_STEPS.clear();
        BLOCKED.clear();
    }
}
