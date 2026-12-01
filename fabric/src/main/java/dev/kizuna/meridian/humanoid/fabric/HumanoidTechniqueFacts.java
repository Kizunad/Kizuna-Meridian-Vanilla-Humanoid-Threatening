package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueHostFacts;
import net.minecraft.world.entity.LivingEntity;

/** 从当前生物实体采集功法宿主需要的移动事实。 */
final class HumanoidTechniqueFacts {
    private HumanoidTechniqueFacts() {
        // 事实只从可信实体读取，不保存第二份环境状态。
    }

    static TechniqueHostFacts inspect(LivingEntity entity) {
        // 五项移动状态始终显式回传，腿法条件不依赖客户端或默认值。
        return TechniqueHostFacts.newBuilder()
                .setGrounded(entity.onGround())
                .setInWater(entity.isInWater())
                .setClimbing(climbing(entity))
                .setRiding(entity.isPassenger())
                .setGliding(entity.isFallFlying())
                .build();
    }

    /**
     * 攀爬要读脚下方块。区块卸载时原版在 DistanceManager.runAllUpdates 里逐个降级区块并发实体卸载回调，
     * 功法框架在回调里收掉出招中的施放、再采集一次事实；这时脚下区块已不就绪，读方块会同步再跑一遍
     * runAllUpdates，清空外层正在遍历的集合，服务器崩在 ReferenceOpenHashSet 上。不就绪就不读，按没在攀爬报。
     */
    private static boolean climbing(LivingEntity entity) {
        return entity.level().hasChunkAt(entity.blockPosition()) && entity.onClimbable();
    }
}
