package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.server.TechniqueService;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.world.entity.LivingEntity;

/**
 * 给生人挂「职守」的公开入口：别的附属在自己的时机来挂、来撤，本模组不认是什么职业。
 *
 * <p>职守记成实体的记分板标签，随实体存盘，重载以后还在；命令和结构 NBT 也能直接打这个标签。</p>
 */
public final class HumanoidDuties {
    /** 不退：不比战力、不看伤势，只有两臂虚脱或没有进攻手段时才撤。 */
    public static final String STAND_GROUND_TAG = "meridian_humanoid.duty.stand_ground";

    /** 守村：村子遭袭击时到钟边守着，不躲；对村里声望极差的玩家和袭击队伍主动出手。只对村民有意义。 */
    public static final String GUARD_VILLAGE_TAG = "meridian_humanoid.duty.guard_village";

    /** 近身守卫：任职方登记的接敌策略，只给非凡人村民使用。 */
    public static final String MELEE_GUARD_TAG = "meridian_humanoid.duty.melee_guard";

    private static final Map<String, Set<String>> pursuitTechniques = new HashMap<>();

    /** 任职方在初始化时登记自己的上任标签和允许在首击前跟进的近身式。 */
    public static void registerWarmupPursuit(String appointmentTag, Set<String> techniques) {
        pursuitTechniques.put(appointmentTag, Set.copyOf(techniques));
    }

    static boolean permitsWarmupPursuit(LivingEntity guard, String technique) {
        return pursuitTechniques.entrySet().stream()
                .anyMatch(duty -> guard.entityTags().contains(duty.getKey()) && duty.getValue().contains(technique));
    }

    public static void appointMeleeGuard(LivingEntity entity) {
        entity.addTag(MELEE_GUARD_TAG);
    }

    public static void dismissMeleeGuard(LivingEntity entity) {
        entity.removeTag(MELEE_GUARD_TAG);
        entity.removeTag(HumanoidMeleeGuard.WITHDRAWN_TAG);
    }

    private HumanoidDuties() {
        // 纯静态入口。
    }

    public static void standGround(LivingEntity entity, boolean enabled) {
        // 挂上或撤掉「不退」；下一次决策起生效。
        if (enabled) {
            entity.addTag(STAND_GROUND_TAG);
        } else {
            entity.removeTag(STAND_GROUND_TAG);
        }
    }

    /**
     * 任职时把两臂肌肉的训练成长抬到给定值（游炁、真炁各一个数），只升不降；凡人不动。
     * 身体这一刻读不到（不是已认领的生人、世界没接好、区域服务不可用）时返回 false，调用方下一 tick 再来。
     */
    public static boolean trainArms(LivingEntity entity, double wanderingQiGrowth, double trueQiGrowth) {
        // 档位按需出生后从身体读回；成长直接记进身体，随身体存盘。
        Optional<HumanoidTier> tier = HumanoidTiers.of(entity);
        if (tier.isEmpty()) {
            return false;
        }
        if (tier.get() != HumanoidTier.MORTAL) {
            double growth = tier.get() == HumanoidTier.TRUE_QI ? trueQiGrowth : wanderingQiGrowth;
            HumanoidTechniqueHost.prepare(entity).body().raiseArmGrowth(growth);
        }
        return true;
    }

    /**
     * 这个个体此刻有没有读得到的身体：物种表里认领了它，世界接好了，区域服务也可用，功法库也找得到它。
     * 和职守档位不是一回事：大脑不接管的（{@code brain = false}，由别的控制器驱动）、
     * 不算生人的（{@code living = false}）登记物种也有身体，这里都算；职守档位只认生人。
     * 功法库按 UUID 在已载入的世界里找宿主：还没加进世界的、加进了一个实体不可见的区块（区块在，但出了视距）的、
     * 正文还没读完的个体，库里找不到，这一刻算读不到；返回 false，不往外抛，调用方等它看得见了再来。
     */
    public static boolean hasBody(LivingEntity entity) {
        return body(entity).isPresent();
    }

    /**
     * 把两臂、两腿肌肉的训练成长各抬到给定值，各自不超过训练定义的上限，只升不降；不分档位，凡人也照抬。
     * 给成长记在别处的人物用：记录由调用方持有，这里只负责落到身体上。
     * 凡是 {@link #hasBody} 的个体都抬，不要求是生人：剧情里由比试控制器驱动的剑客也照抬。
     * 身体这一刻读不到时返回 false，调用方下一 tick 再来。
     */
    public static boolean trainLimbs(LivingEntity entity, double armGrowth, double legGrowth) {
        Optional<HumanoidBodyState> body = body(entity);
        if (body.isEmpty()) {
            return false;
        }
        body.get().raiseArmGrowth(armGrowth);
        body.get().raiseLegGrowth(legGrowth);
        return true;
    }

    private static Optional<HumanoidBodyState> body(LivingEntity entity) {
        // 准备会话时身体按需出生；没认领、世界没接好、区域服务不可用都读不到。
        if (!HumanoidFabric.isReady() || HumanoidSpeciesHooks.claimed(entity).isEmpty()) {
            return Optional.empty();
        }
        // 准备会话要给它发学卷，学卷经功法库按 UUID 找宿主，条件和 HumanoidTechniqueHost 应答 inspect 时一样：
        // 世界里按 UUID 找得到的就是它本人，正文读完了、没读坏。不满足就先不准备，免得学卷那一步抛「没有功法宿主」。
        var access = (HumanoidEntityAccess) entity;
        if (HumanoidFabric.findEntity(entity.getUUID()) != entity || access.meridian$humanoidLoading()
                || access.meridian$humanoidLoadFailed()) {
            return Optional.empty();
        }
        try {
            return Optional.of(HumanoidTechniqueHost.prepare(entity).body());
        } catch (HumanoidEnvironmentClient.Unavailable | TechniqueService.NoHostException unreadable) {
            // 上面查过还是找不到宿主（别的宿主入口的事），同样算这一刻读不到。
            return Optional.empty();
        }
    }

    /**
     * 保底开一条经脉：带这个标签的经脉（例如 {@code human:hand_meridian}）一条都没开时，开其中第一条，
     * 扩容量和出生时开的脉一样；已经有开了的就不动。凡人不动，免得凡人因此变成游炁。
     * 身体这一刻读不到时返回 false，调用方下一 tick 再来。
     */
    public static boolean ensureOpened(LivingEntity entity, String meridianTag) {
        Optional<HumanoidTier> tier = HumanoidTiers.of(entity);
        if (tier.isEmpty()) {
            return false;
        }
        if (tier.get() != HumanoidTier.MORTAL) {
            HumanoidTechniqueHost.prepare(entity).body().openOne(meridianTag,
                    HumanoidFabric.config().openedLumenGain());
        }
        return true;
    }

    public static void guardVillage(LivingEntity entity, boolean enabled) {
        // 挂上或撤掉「守村」；下一次决策起生效。
        if (enabled) {
            entity.addTag(GUARD_VILLAGE_TAG);
        } else {
            entity.removeTag(GUARD_VILLAGE_TAG);
        }
    }

    public static boolean guardsVillage(LivingEntity entity) {
        return entity.entityTags().contains(GUARD_VILLAGE_TAG);
    }

    public static boolean standsGround(LivingEntity entity) {
        return entity.entityTags().contains(STAND_GROUND_TAG);
    }
}
