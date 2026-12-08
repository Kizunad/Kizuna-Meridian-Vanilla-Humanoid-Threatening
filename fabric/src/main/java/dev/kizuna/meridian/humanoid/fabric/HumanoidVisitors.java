package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.Vec3;

/** 单人在约定地点赴会，场次归属及结束条件由发起方保存。 */
public final class HumanoidVisitors {
    static final String VISITOR = "meridian_humanoid.visitor";
    private static final String OPPONENT = "meridian_humanoid.opponent.";
    public static final String YOUTH = "meridian_humanoid.young";

    public record Guest<T extends Mob>(EntityType<T> type, HumanoidTier tier) { }

    private HumanoidVisitors() { }

    static void register() {
        // arrive 创建的来客和旧存档重新载入的来客，都以持久的访客标签认领。
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob && entity.entityTags().contains(VISITOR)) {
                entity.addTag("meridian.no_taunt");
            }
        });
        HumanoidApproaches.register();
    }

    public static Optional<Villager> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name) {
        return arrive(level, feet, visit, name, EntityTypes.VILLAGER);
    }

    /** 生成任一类人物种的来客，入世后照常认领身体；何时恢复行动由发起方决定。 */
    public static <T extends Mob> Optional<T> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name,
                                                     EntityType<T> type) {
        return arrive(level, feet, visit, name, new Guest<>(type, null));
    }

    /** 有指定出生档的访客在认领身体、生成随身背囊前就带上其档位。 */
    public static <T extends Mob> Optional<T> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name,
                                                     Guest<T> form) {
        var type = form.type();
        // 同一次赴约可以在重登后重新绑定已经在场的来客。
        var present = level.getEntity(visit);
        if (present != null && present.entityTags().contains(VISITOR) && type.tryCast(present) != null) {
            return Optional.of(type.tryCast(present));
        }
        // 矮草、花这类可穿行的方块不挡落脚。
        if (!level.hasChunkAt(feet) || !level.getBlockState(feet.below()).isSolid()
                || !passable(level, feet) || !passable(level, feet.above())) {
            return Optional.empty();
        }
        var guest = type.create(level, EntitySpawnReason.EVENT);
        if (guest == null) {
            return Optional.empty();
        }
        guest.setUUID(visit);
        guest.setPos(Vec3.atBottomCenterOf(feet));
        if (!level.noCollision(guest)) {
            return Optional.empty();
        }
        guest.setCustomName(name);
        if (form.tier() != null) {
            guest.addTag(HumanoidTier.TAG_PREFIX + form.tier().id());
        }
        guest.setPersistenceRequired();
        guest.setNoAi(true /* noAi */);
        guest.addTag(VISITOR);
        if (level.addFreshEntity(guest)) {
            return Optional.of(guest);
        }
        return Optional.empty();
    }

    /**
     * 从远处走来：在所有玩家都看不见的地方、离这名玩家 32–64 格处生成，自己走到他身边 5 格内停下、转向他、关掉 AI。
     * 走不到就转成撤走。找不到看不见又走得到的落脚点、或全服在路上的来客已满时为空，发起方过一会儿再试。
     * 走到哪一步看 {@link HumanoidApproaches#phase}；接管后调 {@link HumanoidApproaches#release}。
     */
    public static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                       Guest<T> form) {
        return approach(player, visit, name, form, HumanoidApproaches.Plan.DEFAULT);
    }

    /** 同上，距离和时限由发起方定。 */
    public static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                       Guest<T> form, HumanoidApproaches.Plan plan) {
        return HumanoidApproaches.approach(player, visit, name, form, plan);
    }

    private static boolean passable(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.getCollisionShape(level, pos).isEmpty() && state.getFluidState().isEmpty();
    }

    public static void depart(ServerLevel level, UUID visit) {
        if (level.getEntity(visit) instanceof Mob guest && guest.entityTags().contains(VISITOR)) {
            guest.discard();
        }
    }

    public static Mob swordsman(ServerLevel level, BlockPos feet, Component name) {
        var selection = new HumanoidSpawns.Selection(HumanoidSpecies.VINDICATOR, HumanoidTier.TRUE_QI);
        var guest = HumanoidSpawns.spawn(level, selection, Vec3.atBottomCenterOf(feet), EntitySpawnReason.EVENT);
        guest.setCustomName(name);
        guest.setPersistenceRequired();
        guest.setNoAi(true /* noAi */);
        return guest;
    }

    /** 来客追打指定居民，接触且能看到对方时才走原版伤害入口。 */
    public static void pursue(ServerLevel level, Mob guest, Villager resident) {
        if (!guest.entityTags().contains(VISITOR) || !guest.isAlive() || !resident.isAlive()) {
            return;
        }
        guest.setPose(Pose.STANDING);
        guest.setNoAi(false /* noAi */);
        guest.getNavigation().moveTo(resident, 1.0);
        if (guest.isWithinMeleeAttackRange(resident) && guest.hasLineOfSight(resident)) {
            guest.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            resident.hurtServer(level, level.damageSources().mobAttack(guest), VISITOR_STRIKE);
        }
    }

    private static final float VISITOR_STRIKE = 2.0F;

    /** 双方由同一现场选出，沿可走路径接近；只有到身边且看得见时才打中。 */
    public static void engage(Mob guest, net.minecraft.world.entity.LivingEntity opponent) {
        if (!guest.entityTags().contains(VISITOR) || !guest.isAlive() || !opponent.isAlive()
                || guest.level() != opponent.level()) {
            return;
        }
        guest.setNoAi(false /* noAi */);
        String allowed = OPPONENT + opponent.getStringUUID();
        if (!guest.entityTags().contains(allowed)) {
            clearOpponent(guest);
            guest.addTag(allowed);
        }
        guest.setTarget(opponent);
        guest.getNavigation().moveTo(opponent, 1);
        if (guest.isWithinMeleeAttackRange(opponent) && guest.hasLineOfSight(opponent)) {
            guest.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            var level = (ServerLevel) guest.level();
            opponent.hurtServer(level, level.damageSources().mobAttack(guest), VISITOR_STRIKE);
        }
    }

    static boolean acceptsOpponent(Mob guest, net.minecraft.world.entity.LivingEntity target) {
        if (target == null || !guest.entityTags().contains(VISITOR)) {
            return true;
        }
        if (HumanoidApproaches.onTheWay(guest)) {
            // 走来路上的来客只接受清空目标。
            return false;
        }
        for (String tag : guest.entityTags()) {
            if (tag.startsWith(OPPONENT)) {
                return tag.equals(OPPONENT + target.getStringUUID());
            }
        }
        return true;
    }

    private static void clearOpponent(Mob guest) {
        guest.entityTags().stream().filter(tag -> tag.startsWith(OPPONENT)).findFirst().ifPresent(guest::removeTag);
    }

    /** 制服时停下追逐，来客仍能受击、保命或死亡。 */
    public static void restrain(Mob guest) {
        if (guest.entityTags().contains(VISITOR)) {
            clearOpponent(guest);
            guest.getNavigation().stop();
            guest.setTarget(null);
            guest.setNoAi(true /* noAi */);
            guest.setPose(Pose.SITTING);
        }
    }

    /** 访客沿撤退路径自行走远，保留随身实物直到实际退场。 */
    public static void withdraw(Mob guest, UUID owner) {
        if (guest.entityTags().contains(VISITOR)) {
            clearOpponent(guest);
            guest.addTag(CrisisArrivals.RAIDER_TAG);
            guest.setTarget(null);
            guest.setNoAi(false /* noAi */);
            CrisisRaiders.withdraw(guest, owner);
        }
    }

    /** 这位访客是不是已经在撤（{@link #withdraw} 以后、走远消失以前）。 */
    public static boolean withdrawing(Mob guest) {
        return CrisisRaiders.retreating(guest);
    }
}
