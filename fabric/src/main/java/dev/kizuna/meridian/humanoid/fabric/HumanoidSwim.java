package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.technique.fabric.world.TechniqueAfflictions;
import dev.kizuna.meridian.technique.fabric.world.TechniqueLeapAccess;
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
 * 手上有通到岸上、真在往前挪的路时不插手（追人过河、赶路过河照走）；上了岸就把脚下还给原来那一方。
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
    private static final Map<UUID, Swim> SWIMS = new HashMap<>();

    /** 一次落水。 */
    private static final class Swim {
        private int since;
        private Vec3 from;
        private int movedAt;
        private boolean steering;
        private Path path;
        private Vec3 heading;
        private int searchAt;

        private Swim(Mob mob) {
            since = mob.tickCount;
            from = mob.position();
            movedAt = mob.tickCount;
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
        // 原版会浮的类人才管；被捆着、点了穴、坐着被制住、骑着东西、正出招或跃在半空的不管。
        return mob.isAlive() && !mob.isPassenger() && !mob.isLeashed() && mob.getNavigation().canFloat()
                && HumanoidSpecies.fromEntityId(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString()).isPresent()
                && !HumanoidSpeciesHooks.excluded(mob) && mob.getPose() != Pose.SITTING
                && !mob.entityTags().contains(HumanoidEscape.RESTRAINED_TAG)
                && !TechniqueAfflictions.immobilized(mob) && !HumanoidTechniqueHost.hasActiveCast(mob)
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
        LivingEntity foe = HumanoidBrain.opponent(mob).orElse(mob.getTarget());
        if (foe != null && foe.isAlive() && foe.isInWater() && mob.distanceTo(foe) <= MELEE) {
            return false;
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

    private static boolean steer(Mob mob, Swim swim) {
        var navigation = mob.getNavigation();
        boolean arrived = swim.path == null || swim.path.isDone();
        boolean stalled = mob.tickCount - swim.movedAt >= STALLED_TICKS;
        if (mob.tickCount >= swim.searchAt && (arrived || stalled)) {
            swim.searchAt = mob.tickCount + SEARCH_TICKS;
            swim.movedAt = mob.tickCount;
            Set<BlockPos> shores = shores(mob);
            swim.path = shores.isEmpty() ? null : navigation.createPath(shores, 0);
            swim.heading = shores.isEmpty() ? farShore(mob).orElse(null) : null;
        }
        if (swim.path != null && !swim.path.isDone()) {
            // 赶路那边每拍会重新派路，这里换回来。
            if (navigation.getPath() != swim.path) {
                navigation.moveTo(swim.path, HumanoidVisitors.pace(mob));
            }
        } else if (swim.heading != null) {
            navigation.stop();
            mob.getMoveControl().setWantedPosition(swim.heading.x, mob.getY(), swim.heading.z, HumanoidVisitors.pace(mob));
        } else {
            return false;
        }
        navigation.tick();
        return drift(mob);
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
