package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.inventory.MobInventories;
import dev.kizuna.meridian.inventory.MobInventory;
import dev.kizuna.meridian.medical.SelfCare;
import dev.kizuna.meridian.technique.fabric.world.TechniqueAfflictions;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import dev.kizuna.playeranimation.mobs.MobAnimationServer;
import dev.kizuna.playeranimation.mobs.MobClipIndex;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 有脑子的（实体类型标签 {@code #meridian_humanoid:self_treats}）脱战以后自己治伤：没有对手、{@link #CALM_TICKS} 没挨打、
 * 跟前看不见敌人。伤得重的先退到刚才那个敌人看不见的地方，敌人还在跟前也退；敌人不在跟前、又没处可躲，就原地治。
 * 用的是自己背囊里的东西，怎么治、花多久、断不断归医疗附属的 {@link SelfCare}。
 *
 * <p>躲和治的时候接管这一刻的 AI，不走开、不闲逛；敌人一露面、一挨打立刻交还大脑。</p>
 */
public final class HumanoidSelfCare {
    static final TagKey<EntityType<?>> TREATS = TagKey.create(Registries.ENTITY_TYPE,
            Identifier.fromNamespaceAndPath("meridian_humanoid", "self_treats"));
    /** 这么久没挨打才算脱战。 */
    static final int CALM_TICKS = 100;
    /** 敌人在这么近（格）以内又看得见，就不治。 */
    static final double WATCH_RADIUS = 16;
    private static final String LOOK_OUT = "medical_look_out";
    private static final int CHECK_TICKS = 20;
    /** 头颈躯干有一处或者全身剩不到这么多，或者断了手脚，先躲再治。 */
    private static final double BADLY_HURT = 0.5;
    /** 找躲处从近到远看这么多个点，最远到这么多格。 */
    private static final int COVER_SPOTS = 200;
    private static final double COVER_RADIUS = 14;
    /** 相邻两个点转过的角（弧度）：黄金角，点铺得匀。 */
    private static final double GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));
    /** 躲处离敌人至少还有现在的几成远：不迎着敌人躲。 */
    private static final double AWAY = 0.7;
    /** 走到头也站不到格子正中，四面偏这么多也要看不见。 */
    private static final double SLACK = 0.4;
    /** 找躲处最多算几条路。 */
    private static final int PATH_TRIES = 3;
    /** 遮挡离他这么近（格）才算躲在它后面；近处找不到这样的，才用只是看不见的地方。 */
    private static final double SNUG = 2.5;
    private static final int COVER_HEIGHT = 3;
    private static final int HIDE_MAX_TICKS = 200;
    /** 一轮躲完没治成，这么久以后再试。 */
    private static final int REST_TICKS = 200;
    /** 没躲严、没处躲，敌人还看着：这么久以后再找。 */
    private static final int SEEK_AGAIN_TICKS = 60;
    /** 走着的先站稳这么久再动手：收住脚还会滑出半格，一动就算断。 */
    private static final int SETTLE_TICKS = 10;
    /** 一刻挪得比这（格）慢才算站着。 */
    private static final double STANDING = 0.03;
    private static final Map<UUID, Care> CARES = new HashMap<>();

    private static final class Care {
        private LivingEntity foe;
        private long hurtAt = Long.MIN_VALUE / 2;
        private long hidingUntil;
        /** 躲好以后探头看，或者收住脚站稳，到哪一刻为止。 */
        private long lookingUntil;
        private boolean settled;
        private long restUntil;
        private boolean hid;
    }

    private HumanoidSelfCare() {
        // 状态按 UUID 存，服务端主线程读写。
    }

    static void initialize() {
        VanillaDamageFabric.registerDamageObserver(event -> {
            if (event.target() instanceof Mob mob && treats(mob.getType())
                    && event.input().damageAfterEffects() > 0) {
                if (event.source().getEntity() == null && SelfCare.canDose(mob, new Bag(MobInventories.open(mob)))) {
                    // 毒发不算挨打：包里有解药的要能停下来服，不等毒自己过去。
                    return;
                }
                Care care = CARES.computeIfAbsent(mob.getUUID(), id -> new Care());
                care.hurtAt = mob.level().getGameTime();
                care.hid = false;
                if (event.source().getEntity() instanceof LivingEntity attacker && attacker != mob) {
                    care.foe = attacker;
                }
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> CARES.remove(entity.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CARES.clear());
    }

    /** 有没有脑子给自己治伤。 */
    static boolean treats(EntityType<?> type) {
        return type.builtInRegistryHolder().is(TREATS);
    }

    /** 实体刻里、大脑决策之前调。返回 true 表示这一刻在躲或在治，跳过大脑和原版 AI。 */
    public static boolean tick(Mob mob) {
        if (!(mob.level() instanceof ServerLevel level)) {
            return false;
        }
        Care care = CARES.get(mob.getUUID());
        boolean busy = SelfCare.treating(mob) || care != null && (care.hidingUntil > 0 || care.lookingUntil > 0);
        long now = level.getGameTime();
        if (!busy && Math.floorMod(now + mob.getId(), CHECK_TICKS) != 0) {
            return false;
        }
        if (!treats(mob.getType())) {
            return false;
        }
        if (care == null) {
            // 读档回来、还带着伤的也要治。
            if (mob.getHealth() >= mob.getMaxHealth() || !free(mob)) {
                return false;
            }
            care = CARES.computeIfAbsent(mob.getUUID(), id -> new Care());
        }
        if (mob.getTarget() != null) {
            care.foe = mob.getTarget();
        }
        if (now - care.hurtAt < CALM_TICKS || !free(mob) || fighting(mob)) {
            release(mob, care);
            return false;
        }
        if (care.hidingUntil > 0) {
            return hide(mob, level, care, now);
        }
        boolean exposed = exposed(mob, level, care);
        if (care.lookingUntil > 0) {
            if (exposed) {
                release(mob, care);
                care.hid = false;
                return false;
            }
            hold(mob);
            if (now >= care.lookingUntil) {
                care.lookingUntil = 0;
                return treat(mob, care, now);
            }
            return true;
        }
        if (SelfCare.treating(mob)) {
            if (exposed) {
                release(mob, care);
                care.hid = false;
                return false;
            }
            hold(mob);
            return true;
        }
        if (now < care.restUntil || !mob.onGround() || mob.getHealth() >= mob.getMaxHealth()
                || !SelfCare.canTreat(mob, new Bag(MobInventories.open(mob)))) {
            return false;
        }
        if (!care.hid && SelfCare.badlyHurt(mob, BADLY_HURT) && seekCover(mob, level, care)) {
            care.hidingUntil = now + HIDE_MAX_TICKS;
            return true;
        }
        if (exposed) {
            care.restUntil = now + SEEK_AGAIN_TICKS;
            return false;
        }
        return treat(mob, care, now);
    }

    private static boolean treat(Mob mob, Care care, long now) {
        if (!care.settled && mob.getDeltaMovement().horizontalDistance() > STANDING) {
            care.settled = true;
            care.lookingUntil = now + SETTLE_TICKS;
            hold(mob);
            return true;
        }
        care.settled = false;
        if (!SelfCare.begin(mob, new Bag(MobInventories.open(mob)))) {
            care.restUntil = now + REST_TICKS;
            return false;
        }
        mob.getNavigation().stop();
        hold(mob);
        return true;
    }

    private static boolean hide(Mob mob, ServerLevel level, Care care, long now) {
        if (mob.getNavigation().isDone() || now > care.hidingUntil) {
            // 到了，或者走不到：敌人看不见就在这里治；还看得见，歇一会儿另找一处。
            care.hidingUntil = 0;
            mob.getNavigation().stop();
            if (exposed(mob, level, care)) {
                care.restUntil = now + SEEK_AGAIN_TICKS;
                return false;
            }
            care.hid = true;
            return lookOut(mob, care, now);
        }
        // 大脑和原版 AI 这会儿都不跑，导航和移动自己推进。
        mob.getNavigation().setSpeedModifier(HumanoidRunning.flee(mob));
        mob.getNavigation().tick();
        mob.getMoveControl().tick();
        mob.getLookControl().tick();
        mob.getJumpControl().tick();
        return true;
    }

    /** 停下先探头左右看一眼，再动手治。 */
    private static boolean lookOut(Mob mob, Care care, long now) {
        String clip = HumanoidReactions.skeleton(mob, LOOK_OUT);
        var ticks = MobClipIndex.ticks(clip);
        if (ticks.isEmpty()) {
            return treat(mob, care, now);
        }
        float rate = HumanoidReactionTempo.rate(mob);
        MobAnimationServer.playFrom(mob, clip, now, rate);
        care.lookingUntil = now + Math.round(ticks.getAsInt() / rate);
        hold(mob);
        return true;
    }

    private static void hold(Mob mob) {
        mob.getNavigation().stop();
        mob.setXxa(0);
        mob.setZza(0);
        mob.setSpeed(0);
    }

    private static void release(Mob mob, Care care) {
        care.settled = false;
        if (care.hidingUntil > 0) {
            care.hidingUntil = 0;
            mob.getNavigation().stop();
        }
        if (care.lookingUntil > 0) {
            care.lookingUntil = 0;
            MobAnimationServer.stop(mob, HumanoidReactions.skeleton(mob, LOOK_OUT));
        }
        SelfCare.stop(mob);
    }

    /** 手脚空着、没有别人在摆布他。 */
    private static boolean free(Mob mob) {
        return mob.isAlive() && !mob.isNoAi() && !mob.isPassenger() && !mob.isSleeping()
                && MobInventories.supports(mob) && !mob.entityTags().contains(HumanoidEscape.RESTRAINED_TAG)
                && !TechniqueAfflictions.immobilized(mob) && !HumanoidReactions.led(mob)
                && !HumanoidTravels.travelling(mob) && !HumanoidCharmController.controlled(mob)
                && !HumanoidTechniqueHost.hasActiveCast(mob)
                && !(mob instanceof AbstractVillager villager && villager.isTrading());
    }

    /** 跟前有正在打的对手。 */
    private static boolean fighting(Mob mob) {
        return near(mob, mob.getTarget()) || HumanoidBrain.opponent(mob).filter(foe -> near(mob, foe)).isPresent();
    }

    /** 没在打，可敌人就在跟前看着。接管以后原版不再挑目标，敌人露没露面要自己看：刚才打他的那个；凶的还看玩家。 */
    private static boolean exposed(Mob mob, ServerLevel level, Care care) {
        return near(mob, care.foe) || mob instanceof Enemy && level.players().stream()
                .anyMatch(player -> mob.canAttack(player) && near(mob, player));
    }

    private static boolean near(Mob mob, LivingEntity foe) {
        return foe != null && foe.isAlive() && !(foe instanceof Player player && (player.isCreative()
                || player.isSpectator())) && foe.level() == mob.level() && mob.distanceTo(foe) <= WATCH_RADIUS
                && mob.hasLineOfSight(foe);
    }

    private static boolean seekCover(Mob mob, ServerLevel level, Care care) {
        // 从近到远一处处看：站得住、敌人看不见、不迎着敌人、走得到；紧挨着遮挡的先用。
        LivingEntity foe = care.foe;
        if (foe == null || !foe.isAlive() || foe.level() != level) {
            return false;
        }
        double nearest = mob.distanceTo(foe) * AWAY;
        int paths = 0;
        List<Vec3> loose = new ArrayList<>();
        for (int i = 1; i <= COVER_SPOTS && paths < PATH_TRIES; i++) {
            double radius = COVER_RADIUS * Math.sqrt((double) i / COVER_SPOTS);
            BlockPos column = BlockPos.containing(mob.getX() + radius * Math.cos(i * GOLDEN_ANGLE), mob.getY(),
                    mob.getZ() + radius * Math.sin(i * GOLDEN_ANGLE));
            Optional<Vec3> spot = footing(mob, level, column);
            if (spot.isEmpty() || spot.get().distanceTo(foe.position()) < nearest
                    || !covered(level, foe, spot.get().add(0, mob.getEyeHeight(), 0))) {
                continue;
            }
            if (!snug(level, foe, spot.get().add(0, mob.getEyeHeight(), 0))) {
                loose.add(spot.get());
                continue;
            }
            paths++;
            if (go(mob, spot.get())) {
                return true;
            }
        }
        return loose.stream().limit(PATH_TRIES).anyMatch(spot -> go(mob, spot));
    }

    private static boolean go(Mob mob, Vec3 spot) {
        var path = mob.getNavigation().createPath(BlockPos.containing(spot), 0);
        return path != null && path.canReach() && mob.getNavigation().moveTo(path, HumanoidRunning.flee(mob));
    }

    /** 朝敌人那边看，遮挡就在跟前。 */
    private static boolean snug(ServerLevel level, LivingEntity foe, Vec3 head) {
        var hit = level.clip(new ClipContext(head, foe.getEyePosition(), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, foe));
        return hit.getType() != HitResult.Type.MISS && hit.getLocation().distanceTo(head) <= SNUG;
    }

    /** 这一格上下几格里站得住、不泡水的地方，先看离脚下近的。 */
    private static Optional<Vec3> footing(Mob mob, ServerLevel level, BlockPos column) {
        for (int step = 0; step <= 2 * COVER_HEIGHT; step++) {
            BlockPos at = column.above(step % 2 == 0 ? step / 2 : -(step + 1) / 2);
            if (!level.hasChunkAt(at) || !mob.getNavigation().isStableDestination(at)) {
                continue;
            }
            Vec3 feet = Vec3.atBottomCenterOf(at);
            AABB body = mob.getDimensions(Pose.STANDING).makeBoundingBox(feet);
            if (level.noCollision(mob, body) && !level.containsAnyLiquid(body)) {
                return Optional.of(feet);
            }
        }
        return Optional.empty();
    }

    /** 正中和四面偏一点都看不见。 */
    private static boolean covered(ServerLevel level, LivingEntity foe, Vec3 head) {
        return hidden(level, foe, head) && hidden(level, foe, head.add(SLACK, 0, 0)) && hidden(level, foe, head.add(-SLACK, 0, 0))
                && hidden(level, foe, head.add(0, 0, SLACK)) && hidden(level, foe, head.add(0, 0, -SLACK));
    }

    static boolean hidden(ServerLevel level, LivingEntity foe, Vec3 head) {
        return level.clip(new ClipContext(foe.getEyePosition(), head, ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, foe)).getType() != HitResult.Type.MISS;
    }

    /** GameTest 用：敌人这会儿是谁。 */
    static Optional<LivingEntity> foe(Mob mob) {
        return Optional.ofNullable(CARES.get(mob.getUUID())).map(care -> care.foe);
    }

    /** 自己的背囊。 */
    private record Bag(MobInventory inventory) implements SelfCare.Pack {
        @Override
        public int size() {
            return MobInventory.SIZE;
        }

        @Override
        public ItemStack peek(int slot) {
            return inventory.peek(slot);
        }

        @Override
        public void takeOne(int slot) {
            inventory.extract(slot, 1);
        }
    }
}
