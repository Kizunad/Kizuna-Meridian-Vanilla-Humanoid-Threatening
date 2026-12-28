package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.technique.fabric.world.TechniqueWeaponLengths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 对手站在高处（或深处）、没有路过去时怎么办。功法的起手距离只比水平远近，对手正在头顶两格也算「在跟前」，
 * 不拦的话人会站在底下一直对空出招。这里管三件事：
 * <ol>
 *     <li>两人身子在高低上一点不重叠，近身的式就不进候选（{@link #apart}）；</li>
 *     <li>连着 {@link #PATIENCE} 刻走不过去、手上又没有远程的，退到对手够不着的地方守着（{@link #holding}），
 *     对手下来、或者有了路，当场接着打；</li>
 *     <li>别的附属办比试的，用 {@link #evaded} 问对手连着躲了多久，自己定这一场算不算。</li>
 * </ol>
 */
public final class HumanoidReach {
    /** 比试里对手连着躲这么久（十二秒），就当他不打了。 */
    public static final int EVADED_TICKS = 240;
    /** 走不过去以后先找路这么久（三秒）：绕、跳、翻都在这段里试，还不行才退开。 */
    static final int PATIENCE = 60;
    /** 对手没挪地方时，隔这么久才重新寻一次路。 */
    private static final int PATH_TICKS = 40;
    /** 够得着的地方站满这么久才重新算起：在高台边上蹦下来一下又上去，不清零。 */
    private static final int BACK_TICKS = 20;
    /** 这么久没人问过，先前数的作废。 */
    private static final int STALE_TICKS = 100;
    /** 高低对得上、看得见、水平离得这么近：就是在跟前打，差的一步半步不算躲。 */
    private static final double FACE_TO_FACE = 2.5;
    /** 打中过同一层的对手，这么久之内都算够得着。 */
    private static final int LANDED_TICKS = 40;
    /** 没有「够得着多远」这一项的对手按这么远算。 */
    private static final double MOB_REACH = 2;
    /** 退到对手够得着的距离以外，再多退这么多。 */
    private static final double SPARE = 1.5;
    /** 守着时刚被射中过的，这么久之内找得到遮挡就躲过去。 */
    private static final int SHOT_TICKS = 100;
    private static final int[] COVER_STEPS = {4, 8, 12};
    private static final int COVER_DIRECTIONS = 8;
    private static final Map<UUID, Watch> WATCHES = new HashMap<>();

    private static final class Watch {
        private UUID target;
        private BlockPos spot;
        private long asked;
        private long pathed;
        private boolean noWay;
        private long since = -1;
        private long back = -1;
        private long held = Long.MIN_VALUE / 2;
    }

    private HumanoidReach() {
        // 状态按 UUID 存，服务端主线程读写。
    }

    static void initialize() {
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> WATCHES.remove(entity.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> WATCHES.clear());
    }

    /** 两人的身子在高低上完全错开：一个的脚不低于另一个的头顶。站着怎么挥都打不着。 */
    static boolean apart(LivingEntity mob, LivingEntity target) {
        AABB own = mob.getBoundingBox();
        AABB other = target.getBoundingBox();
        return other.minY >= own.maxY || own.minY >= other.maxY;
    }

    /**
     * 对手连着多少刻躲在 mob 够不着、也走不过去的地方；没躲是 0。隔得比它盯得住的还远不算躲，那归「走远了」管。
     * 每刻、每次决策都可以问，寻路自己限次数；两边问的是同一份数。
     */
    public static int evaded(Mob mob, LivingEntity target) {
        long now = mob.level().getGameTime();
        Watch watch = WATCHES.computeIfAbsent(mob.getUUID(), id -> new Watch());
        if (!target.getUUID().equals(watch.target) || now - watch.asked > STALE_TICKS) {
            watch = new Watch();
            watch.target = target.getUUID();
            WATCHES.put(mob.getUUID(), watch);
        }
        watch.asked = now;
        if (unreachable(mob, target, watch, now)) {
            watch.back = -1;
            if (watch.since < 0) {
                watch.since = now;
            }
        } else if (watch.since >= 0) {
            if (watch.back < 0) {
                watch.back = now;
            }
            if (now - watch.back >= BACK_TICKS) {
                watch.since = -1;
                watch.back = -1;
            }
        }
        return watch.since < 0 ? 0 : (int) (now - watch.since);
    }

    private static boolean unreachable(Mob mob, LivingEntity target, Watch watch, long now) {
        boolean before = mob.isWithinMeleeAttackRange(target)
                || !apart(mob, target) && horizontal(mob.position(), target.position()) <= FACE_TO_FACE;
        if (before && mob.hasLineOfSight(target) || landed(mob, target)
                || mob.distanceTo(target) > mob.getAttributeValue(Attributes.FOLLOW_RANGE)) {
            return false;
        }
        BlockPos spot = target.blockPosition();
        if (!spot.equals(watch.spot) || now - watch.pathed >= PATH_TICKS) {
            Path path = mob.getNavigation().createPath(target, 0);
            if (path == null || path.getEndNode() == null) {
                // 人在半空时导航不算路，说不准：照上一次的答案，下一刻再问。同一层的人，旧答案过一阵就不算数。
                return watch.noWay && (apart(mob, target) || now - watch.pathed <= 2 * PATH_TICKS);
            }
            watch.spot = spot;
            watch.pathed = now;
            watch.noWay = !arrives(mob, target, path);
        }
        return watch.noWay;
    }

    /**
     * 两秒内打中过站在同一层的他：绕着步子打的人一进一退，退开的那几刻不能当成够不着。
     * 问的是「最近谁打了他」，不问最近一次挨的是什么伤：伤口流血也算一次挨伤，会把这一剑盖掉。
     * 对手在高处时不看这个：兵器长的往上递一剑偶尔够得着，他照样是在躲。
     */
    private static boolean landed(Mob mob, LivingEntity target) {
        if (apart(mob, target)) {
            return false;
        }
        return target.getLastHurtByMob() == mob
                && target.tickCount - target.getLastHurtByMobTimestamp() <= LANDED_TICKS;
    }

    /** 沿这条路走到头，是不是就在对手跟前、高低也对得上。导航说「到得了」不算数：对手踩着方块边时，它量的是边外那一格的地面。 */
    private static boolean arrives(Mob mob, LivingEntity target, Path path) {
        Vec3 end = Vec3.atBottomCenterOf(path.getEndNode().asBlockPos());
        AABB there = mob.getBoundingBox().move(end.subtract(mob.position()));
        AABB other = target.getBoundingBox();
        if (other.minY >= there.maxY || there.minY >= other.maxY) {
            return false;
        }
        if (path.canReach()) {
            return true;
        }
        // 到不了那一格、却停得到旁边：从那儿看得见他就打得着；看不见，就是中间隔着东西。
        return horizontal(end, target.position()) <= FACE_TO_FACE && !hidden(mob, target, end);
    }

    /** 大脑每次决策问一次：这会儿该不该退开守着。melee 为假（有远程可用、正在撤、正出着一式）时只接着数，不守。 */
    static boolean holdOff(Mob mob, LivingEntity target, boolean melee) {
        int ticks = evaded(mob, target);
        Watch watch = WATCHES.get(mob.getUUID());
        boolean already = holding(mob);
        // 贴在高台根下抬头看不见人，也算知道他在上面；隔得远又看不见的才不管。
        boolean aware = already || mob.hasLineOfSight(target)
                || horizontal(mob.position(), target.position()) <= grasp(target) + SPARE;
        if (!melee || ticks < PATIENCE || !apart(mob, target) || !aware) {
            watch.held = Long.MIN_VALUE / 2;
            return false;
        }
        watch.held = mob.level().getGameTime();
        return true;
    }

    /** 正退开守着：别的派路（来客追人、脱困拆墙）这时不再把它往对手脚下带。 */
    static boolean holding(Mob mob) {
        Watch watch = WATCHES.get(mob.getUUID());
        return watch != null && mob.level().getGameTime() - watch.held <= PATH_TICKS;
    }

    /** 守着时的去处：被射中过就先找遮挡；离对手够远就站住面对他；不够远就再退，退不动也站住。 */
    static HumanoidMotion.Directive post(Mob mob, LivingEntity target, HumanoidMotion.Directive previous) {
        if (shotBy(mob, target)) {
            if (!mob.hasLineOfSight(target)) {
                return HumanoidMotion.Directive.FACING;
            }
            var cover = cover(mob, target);
            if (cover.isPresent()) {
                return HumanoidMotion.Directive.moveTo(cover.get(), HumanoidMotion.Pace.FLEE);
            }
        }
        double safe = grasp(target) + SPARE;
        if (HumanoidMotion.distance(mob, target) >= safe) {
            return HumanoidMotion.Directive.FACING;
        }
        return HumanoidMotion.retreatPoint(mob, target, previous, safe)
                .or(() -> HumanoidMotion.retreatPoint(mob, target, previous, 0))
                .map(point -> HumanoidMotion.Directive.moveTo(point, HumanoidMotion.Pace.FLEE))
                .orElse(HumanoidMotion.Directive.FACING);
    }

    /** 对手站着不动够得着多远：玩家按原版的出手距离，加上手里兵器的长度。 */
    static double grasp(LivingEntity target) {
        var range = target.getAttribute(Attributes.ENTITY_INTERACTION_RANGE);
        return (range == null ? MOB_REACH : range.getValue()) + TechniqueWeaponLengths.of(target.getMainHandItem());
    }

    private static boolean shotBy(Mob mob, LivingEntity target) {
        var last = mob.getLastDamageSource();
        return last != null && last.getEntity() == target && last.getDirectEntity() != target
                && mob.getLastHurtByMob() == target
                && mob.tickCount - mob.getLastHurtByMobTimestamp() <= SHOT_TICKS;
    }

    private static Optional<Vec3> cover(Mob mob, LivingEntity target) {
        // 由近到远三圈、每圈八个方向，取对手看不见、又走得到的一处。
        for (int step : COVER_STEPS) {
            Set<BlockPos> spots = new HashSet<>();
            for (int index = 0; index < COVER_DIRECTIONS; index++) {
                Vec3 way = new Vec3(step, 0, 0).yRot((float) (2 * Math.PI * index / COVER_DIRECTIONS));
                Vec3 spot = mob.position().add(way);
                BlockPos feet = BlockPos.containing(spot);
                if (mob.isWithinHome(feet) && hidden(mob, target, spot)
                        && mob.level().noCollision(mob, mob.getBoundingBox().move(way))) {
                    spots.add(feet);
                }
            }
            if (!spots.isEmpty()) {
                Path path = mob.getNavigation().createPath(spots, 0);
                if (path != null && path.canReach()) {
                    return Optional.of(Vec3.atBottomCenterOf(path.getTarget()));
                }
            }
        }
        return Optional.empty();
    }

    private static boolean hidden(Mob mob, LivingEntity target, Vec3 spot) {
        return mob.level().clip(new ClipContext(target.getEyePosition(), spot.add(0, mob.getEyeHeight(), 0),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, target)).getType() != HitResult.Type.MISS;
    }

    private static double horizontal(Vec3 from, Vec3 to) {
        return Math.hypot(to.x - from.x, to.z - from.z);
    }
}
