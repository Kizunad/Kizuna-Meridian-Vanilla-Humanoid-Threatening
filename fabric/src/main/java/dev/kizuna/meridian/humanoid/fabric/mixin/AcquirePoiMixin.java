package dev.kizuna.meridian.humanoid.fabric.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.kizuna.meridian.humanoid.fabric.HumanoidApproaches;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正照类人派的路走着的，原版大脑不许顺手替他认床、认工位、认钟：路过一趟就把名额占住，镇上真住着的人反倒没得用。
 * 只是这一刻不去认；他早就有的家、活计、集合处一样不动，路走完、放了手，下一刻照原版接着认。
 */
@Mixin(AcquirePoi.class)
public abstract class AcquirePoiMixin {
    // create 里真正去找、去占的那一段（ServerLevel、PathfinderMob、时刻）。
    @Inject(method = "lambda$create$3", at = @At("HEAD"), cancellable = true)
    private static void meridian$notOnTheRoad(CallbackInfoReturnable<Boolean> result,
                                              @Local(argsOnly = true) PathfinderMob body) {
        if (HumanoidApproaches.sent(body)) {
            result.setReturnValue(false);
        }
    }
}
