package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.server.TechniqueService;
import java.util.Optional;
import net.minecraft.world.entity.LivingEntity;

/** 给别的附属查一个生人是哪一档；身体还没出生的会在这里按需出生，和大脑第一次遇到威胁时一样。 */
public final class HumanoidTiers {
    private HumanoidTiers() {
        // 纯静态入口。
    }

    /**
     * 这个生人的档位。不是已认领的生人、世界还没接好、区域服务这一刻不可用、或功法库这一刻找不到它时为空，调用方下一 tick 再问。
     * 功法库找不到的情形见 {@link #reachable}：这些时候返回空，不准备、不往外抛。
     */
    public static Optional<HumanoidTier> of(LivingEntity entity) {
        // 准备会话时身体按需出生、按学卷表学卷；档位从身体快照读回，和生成命令、body status 同一口径。
        if (!HumanoidFabric.isReady() || !HumanoidSpeciesHooks.isLivingHumanoid(entity) || !reachable(entity)) {
            return Optional.empty();
        }
        try {
            return Optional.of(HumanoidTier.of(HumanoidTechniqueHost.prepare(entity).body().snapshot()));
        } catch (HumanoidEnvironmentClient.Unavailable | TechniqueService.NoHostException unreadable) {
            // 上面查过还是找不到宿主（别的宿主入口的事），同样算这一刻读不到。
            return Optional.empty();
        }
    }

    /**
     * 功法库这一刻找不找得到它。准备会话要给它发学卷，学卷经功法库按 UUID 找宿主，
     * 条件和 {@link HumanoidTechniqueHost} 应答 inspect 时一样：世界里按 UUID 找得到的就是它本人，正文读完了、没读坏。
     * 还没加进世界的、加进了一个实体不可见的区块（区块在，但出了视距）的、正文还在读或读坏了的，都找不到；
     * 这时候准备会话，学卷那一步会抛「没有功法宿主」，在服务器 tick 里就是崩服，所以先问这里。
     */
    static boolean reachable(LivingEntity entity) {
        var access = (HumanoidEntityAccess) entity;
        return HumanoidFabric.findEntity(entity.getUUID()) == entity && !access.meridian$humanoidLoading()
                && !access.meridian$humanoidLoadFailed();
    }
}
