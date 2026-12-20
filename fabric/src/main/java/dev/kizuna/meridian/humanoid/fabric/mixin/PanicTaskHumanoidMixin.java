package dev.kizuna.meridian.humanoid.fabric.mixin;

import dev.kizuna.meridian.humanoid.fabric.HumanoidBrain;
import dev.kizuna.meridian.humanoid.fabric.HumanoidReactions;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.behavior.VillagerPanicTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 被大脑接管的村民由大脑判断撤退，正照类人派的路走着的（逃、走来、撤）也不许改道：原版恐慌不再因受击或近处敌对启动。 */
@Mixin(VillagerPanicTrigger.class)
public abstract class PanicTaskHumanoidMixin {
    @Unique
    private static boolean meridian$calm(LivingEntity entity) {
        return HumanoidBrain.managed(entity) || entity instanceof Mob mob && HumanoidReactions.led(mob);
    }

    @Inject(method = "isHurt", at = @At("HEAD"), cancellable = true)
    private static void meridian$brainOwnsHurt(LivingEntity entity, CallbackInfoReturnable<Boolean> callback) {
        // 受击记忆仍保留给大脑读取，只是不触发原版恐慌。
        if (meridian$calm(entity)) {
            callback.setReturnValue(false /* hurt */);
        }
    }

    @Inject(method = "hasHostile", at = @At("HEAD"), cancellable = true)
    private static void meridian$brainOwnsHostile(LivingEntity entity, CallbackInfoReturnable<Boolean> callback) {
        // 近处敌对记忆仍保留给大脑读取，只是不触发原版恐慌。
        if (meridian$calm(entity)) {
            callback.setReturnValue(false /* hostileNearby */);
        }
    }
}
