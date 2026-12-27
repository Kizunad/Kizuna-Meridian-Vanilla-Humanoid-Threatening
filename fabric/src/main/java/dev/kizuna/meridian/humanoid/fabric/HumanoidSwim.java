package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.technique.fabric.world.TechniqueAfflictions;
import dev.kizuna.meridian.technique.fabric.world.TechniqueLeapAccess;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

/**
 * 掉进深水的类人：先浮住，再朝最近的岸游。村民身体的浮水是原版大脑里的一条任务，类人大脑接手时那条不跑，这里补上；
 * 灾厄村民、流浪商人、女巫的浮水是原版目标，不受影响，但原版要等到闲逛才上岸，这里一并接过来。
 * 手上有通到岸上、真在往前挪的路时不插手（赶路过河、逃命照走）；上了岸就把脚下还给原来那一方。
 * 对手在岸上的先上岸再打，朝对手那边的岸游；对手也在水里、近在手边的就地打，两边都没动静了照样上岸。
 * 只管原版本来就会浮的种类：僵尸、骷髅、猪灵照旧沉底。
 */
public final class HumanoidSwim {
    /** 关着 AI 的来客落了水，暂时放开让他游；上岸后重新站住。记在标签上，半路重载也认得。 */
    static final String ROUSED_TAG = "meridian_humanoid.swim_roused";
    /** 与原版浮水同一个概率。 */
    private static final float BOB_CHANCE = 0.8F;
    /** 落水这么多刻以后还没有自己的路，才接过来。 */
    private static final int GRACE_TICKS = 10;
    /** 有路却这么多刻没挪出 {@link #PROGRESS} 格，也接过来。 */
    private static final int STALLED_TICKS = 60;
    private static final double PROGRESS = 1;
    /** 找岸的间隔。 */
    private static final int SEARCH_TICKS = 20;
    /** 近处一圈圈找得着落脚的岸，最远这么多格；找到第一处以后再多看几圈，交给寻路挑最近走得到的。 */
    private static final int NEAR = 24;
    private static final int EXTRA_RINGS = 2;
    /** 近处没有岸时按地表粗找：往十六个方向，每隔几格看一眼。 */
    private static final int FAR = 96;
    private static final int FAR_STEP = 8;
    private static final int DIRECTIONS = 16;
    /** 对手近到这么几格，在水里接着打。 */
    private static final double MELEE = 3;
    /** 被人挡住时往侧面让这么远、让这么多刻，再重新找岸。 */
    private static final double ASIDE = 1.5;
    private static final int ASIDE_TICKS = 40;
    /** 贴到这么近算挡着。 */
    private static final double TOUCHING = 0.4;
    private static final Map<UUID, Swim> SWIMS = new HashMap<>();

    /** 一次落水。 */
    private static final class Swim {
        private int since;
        private Vec3 from;
        private int movedAt;
        private int foughtAt;
        private boolean steering;
        private Path path;
        private Vec3 heading;
        private double pace;
        private int searchAt;
        /** 朝对手那边游不动过，这次落水就只找最近的岸。 */
        private boolean balked;
        private boolean left;

        private Swim(Mob mob) {
            since = mob.tickCount;
            from = mob.position();
            movedAt = mob.tickCount;
            foughtAt = mob.tickCount;
        }
    }

    private HumanoidSwim() {
        // 服务端主线程读写。
    }

    static void register() {
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> SWIMS.remove(entity.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> SWIMS.clear());
    }

    /** 这一刻是不是在被带着往岸上游。 */
    static boolean steering(Mob mob) {
        Swim swim = SWIMS.get(mob.getUUID());
        return swim != null && swim.steering;
    }

    /** 该浮的时候浮一下，与原版浮水目标同一口径。返回这一刻要不要浮。 */
    static boolean keepAfloat(Mob mob) {
        boolean sinking = mob.isInWater() && mob.getFluidHeight(FluidTags.WATER) > mob.getFluidJumpThreshold()
                || mob.isInLava();
        if (sinking && mob.getRandom().nextFloat() < BOB_CHANCE) {
            mob.getJumpControl().jump();
        }
        return sinking;
    }

    /** 拆块、绕路时原版 AI 不跑，浮水要自己推进。 */
    public static void floatAlone(Mob mob) {
        if (keepAfloat(mob)) {
            mob.getJumpControl().tick();
        }
    }

    /** 实体刻末尾调：关了 AI 站着的来客落进深水会定在水里憋死，放开让他自己游上来。 */
    public static void rouse(Mob mob) {
        if (mob.isNoAi() && mob.isInWater() && mob.entityTags().contains(HumanoidVisitors.VISITOR)
                && swims(mob) && deep(mob)) {
            mob.addTag(ROUSED_TAG);
            mob.setNoAi(false /* noAi */);
        }
    }

    /** 实体刻里调，在大脑和原版 AI 之前。返回 true 表示这一刻在往岸上游，别的都不跑。 */
    public static boolean tick(Mob mob) {
        Swim swim = SWIMS.get(mob.getUUID());
        boolean roused = mob.entityTags().contains(ROUSED_TAG);
        if (swim == null && !roused && !mob.isInWater()) {
            return false;
        }
        if (mob.onGround() && !mob.isInWater() || !swims(mob)) {
            land(mob, swim, roused);
            return false;
        }
        if (swim == null) {
            if (!roused && !deep(mob)) {
                return false;
            }
            swim = new Swim(mob);
            SWIMS.put(mob.getUUID(), swim);
        }
        if (mob.position().distanceTo(swim.from) >= PROGRESS) {
            swim.from = mob.position();
            swim.movedAt = mob.tickCount;
        }
        if (swinging(mob) || HumanoidTechniqueHost.hasActiveCast(mob)) {
            // 出招只记在这里，不算挪动。
            swim.foughtAt = mob.tickCount;
        }
        if (!swim.steering) {
            if (!roused && !stranded(mob, swim)) {
                return false;
            }
            swim.steering = true;
        }
        return steer(mob, swim) || roused && drift(mob);
    }

    private static void land(Mob mob, Swim swim, boolean roused) {
        // 上了岸：路是这里派的就撤掉，原来那一方重新寻路；放开的来客重新站住。
        SWIMS.remove(mob.getUUID());
        if (swim != null && swim.steering) {
            mob.getNavigation().stop();
        }
        if (roused && mob.onGround() && !mob.isInWater()) {
            mob.removeTag(ROUSED_TAG);
            if (!claimed(mob)) {
                HumanoidVisitors.halt(mob);
            }
        }
    }

    private static boolean claimed(Mob mob) {
        // 游的这会儿发起方已经叫他接着走、撤走、还手的，上岸不再叫停。
        return HumanoidTravels.phase(mob.getUUID()).filter(HumanoidTravels.Phase.WALKING::equals).isPresent()
                || HumanoidVisitors.withdrawing(mob) || HumanoidReactions.busy(mob) || mob.getTarget() != null;
    }

    private static boolean swims(Mob mob) {
        // 原版会浮的类人才管；被捆着、点了穴、坐着被制住、骑着东西或跃在半空的不管。
        return mob.isAlive() && !mob.isPassenger() && !mob.isLeashed() && mob.getNavigation().canFloat()
                && HumanoidSpecies.fromEntityId(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString()).isPresent()
                && !HumanoidSpeciesHooks.excluded(mob) && mob.getPose() != Pose.SITTING
                && !mob.entityTags().contains(HumanoidEscape.RESTRAINED_TAG)
                && !TechniqueAfflictions.immobilized(mob)
                && ((TechniqueLeapAccess) mob).meridian$getLeap() == null;
    }

    private static boolean deep(Mob mob) {
        // 一格深的浅水能站着走，不算。
        BlockPos feet = mob.blockPosition();
        return water(mob, feet) && (water(mob, feet.above()) || water(mob, feet.below()));
    }

    private static boolean water(Mob mob, BlockPos at) {
        return mob.level().getFluidState(at).is(FluidTags.WATER);
    }

    private static boolean stranded(Mob mob, Swim swim) {
        if (mob.tickCount - swim.since < GRACE_TICKS) {
            return false;
        }
        LivingEntity foe = foe(mob);
        if (foe != null && foe.isInWater() && mob.distanceTo(foe) <= MELEE) {
            return mob.tickCount - Math.max(swim.movedAt, swim.foughtAt) >= STALLED_TICKS;
        }
        if (foe != null && !foe.isInWater() && !leaving(mob)) {
            return true;
        }
        if (mob.tickCount - swim.movedAt >= STALLED_TICKS) {
            return true;
        }
        Path path = mob.getNavigation().getPath();
        if (path == null || path.isDone() || !path.canReach()) {
            return true;
        }
        // 通到岸上的路、追水里的人的路照走；闲逛到水里别处的不算。
        return water(mob, path.getEndNode().asBlockPos()) && (foe == null || !foe.isInWater());
    }

    /** 真在挥手。村民身体不推进挥手的计时，挥过一次标记就再不落下，只看标记会当他一直在打。 */
    static boolean swinging(Mob mob) {
        return mob.swinging && mob.swingTime > 0;
    }

    private static LivingEntity foe(Mob mob) {
        LivingEntity foe = HumanoidBrain.opponent(mob).orElse(mob.getTarget());
        return foe != null && foe.isAlive() ? foe : null;
    }

    private static boolean leaving(Mob mob) {
        // 在逃、在撤、走来路上的：脚下的去处不是对手。
        return HumanoidReactions.led(mob) || HumanoidBrain.directive(mob.getUUID())
                .filter(directive -> directive.pace() == HumanoidMotion.Pace.FLEE).isPresent();
    }

    /** 对手在岸上时通到他跟前的路；游不过去的为空。不走这条，追人过河会被拉回原来那边。 */
    private static Optional<Path> towardFoe(Mob mob) {
        LivingEntity foe = foe(mob);
        if (foe == null || foe.isInWater() || leaving(mob)) {
            return Optional.empty();
        }
        return Optional.ofNullable(mob.getNavigation().createPath(foe, 0))
                .filter(path -> path.canReach() && !water(mob, path.getEndNode().asBlockPos()));
    }

    private static boolean steer(Mob mob, Swim swim) {
        var navigation = mob.getNavigation();
        boolean arrived = swim.path == null || swim.path.isDone();
        boolean stalled = mob.tickCount - swim.movedAt >= STALLED_TICKS;
        if (mob.tickCount >= swim.searchAt && (arrived || stalled)) {
            swim.searchAt = mob.tickCount + SEARCH_TICKS;
            swim.movedAt = mob.tickCount;
            // 有对手的按自己的腿力放开了游，不慢悠悠晃过去。
            double pace = HumanoidVisitors.pace(mob);
            swim.pace = foe(mob) == null ? pace : Math.max(pace, HumanoidRunning.pace(mob));
            swim.balked |= stalled;
            Optional<Vec3> aside = stalled ? aside(mob, swim) : Optional.empty();
            if (aside.isPresent()) {
                swim.searchAt = mob.tickCount + ASIDE_TICKS;
                swim.path = null;
                swim.heading = aside.get();
                return paddle(mob, swim);
            }
            // 朝对手那边游不动了就改去最近的岸。
            Optional<Path> chase = swim.balked ? Optional.empty() : towardFoe(mob);
            Set<BlockPos> shores = chase.isPresent() ? Set.of() : shores(mob);
            swim.path = chase.orElseGet(() -> shores.isEmpty() ? null : navigation.createPath(shores, 0));
            swim.heading = swim.path == null && shores.isEmpty() ? farShore(mob).orElse(null) : null;
        }
        if (swim.path != null && !swim.path.isDone()) {
            // 赶路那边每拍会重新派路，这里换回来。
            if (navigation.getPath() != swim.path) {
                navigation.moveTo(swim.path, swim.pace);
            }
            // 去处没变时寻路会把大脑先前那条路原样还回来，速度也还是大脑定的，单独换掉。
            navigation.setSpeedModifier(swim.pace);
        } else if (swim.heading != null) {
            return paddle(mob, swim);
        } else {
            return false;
        }
        navigation.tick();
        return drift(mob);
    }

    /** 不走寻路，直着朝一处游。 */
    private static boolean paddle(Mob mob, Swim swim) {
        mob.getNavigation().stop();
        mob.getMoveControl().setWantedPosition(swim.heading.x, mob.getY(), swim.heading.z, swim.pace);
        return drift(mob);
    }

    /** 有人贴身挡着时往他侧面让开的去处。寻路不认活物，不让开的话每回找到的都是同一条挡着的路。 */
    private static Optional<Vec3> aside(Mob mob, Swim swim) {
        LivingEntity blocker = mob.level().getEntitiesOfClass(LivingEntity.class,
                        mob.getBoundingBox().inflate(TOUCHING),
                        other -> other != mob && other.isAlive() && !other.isSpectator())
                .stream().min(Comparator.comparingDouble(mob::distanceToSqr)).orElse(null);
        if (blocker == null) {
            return Optional.empty();
        }
        Vec3 toward = blocker.position().subtract(mob.position()).horizontal();
        if (toward.lengthSqr() < 1.0E-4) {
            toward = mob.getLookAngle().horizontal();
        }
        // 一直往同一边让，挡着的是一排人也绕得过去；那边是墙才换边。
        Vec3 left = new Vec3(-toward.z, 0, toward.x).normalize().scale(ASIDE);
        for (int side = 0; side < 2; side++) {
            Vec3 way = swim.left ? left : left.reverse();
            if (mob.level().noCollision(mob, mob.getBoundingBox().move(way))) {
                return Optional.of(mob.position().add(way));
            }
            swim.left = !swim.left;
        }
        return Optional.empty();
    }

    private static boolean drift(Mob mob) {
        // 这一刻原版 AI 不跑，移动、转头、浮水按原版的次序自己推进。
        mob.getMoveControl().tick();
        mob.getLookControl().tick();
        keepAfloat(mob);
        mob.getJumpControl().tick();
        return true;
    }

    /** 与水面齐平或高一格、站得住的落脚处，由近及远。 */
    private static Set<BlockPos> shores(Mob mob) {
        var level = (ServerLevel) mob.level();
        BlockPos feet = mob.blockPosition();
        int top = feet.getY();
        while (top - feet.getY() < NEAR && water(mob, feet.atY(top))) {
            top++;
        }
        Set<BlockPos> found = new HashSet<>();
        int last = NEAR;
        for (int ring = 1; ring <= last; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                int stride = Math.abs(dx) == ring ? 1 : 2 * ring;
                for (int dz = -ring; dz <= ring; dz += stride) {
                    BlockPos column = new BlockPos(feet.getX() + dx, top, feet.getZ() + dz);
                    if (!level.isLoaded(column)) {
                        continue;
                    }
                    for (BlockPos spot : new BlockPos[] {column, column.above()}) {
                        if (CrisisArrivals.standable(level, spot)) {
                            found.add(spot);
                            break;
                        }
                    }
                }
            }
            if (!found.isEmpty() && last == NEAR) {
                last = Math.min(NEAR, ring + EXTRA_RINGS);
            }
        }
        return found;
    }

    private static Optional<Vec3> farShore(Mob mob) {
        var level = (ServerLevel) mob.level();
        for (int distance = NEAR; distance <= FAR; distance += FAR_STEP) {
            for (int i = 0; i < DIRECTIONS; i++) {
                double angle = 2 * Math.PI * i / DIRECTIONS;
                BlockPos column = BlockPos.containing(mob.getX() + Math.cos(angle) * distance, 0,
                        mob.getZ() + Math.sin(angle) * distance);
                if (!level.isLoaded(column)) {
                    continue;
                }
                BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
                if (CrisisArrivals.standable(level, ground)) {
                    return Optional.of(Vec3.atBottomCenterOf(ground));
                }
            }
        }
        return Optional.empty();
    }
}
