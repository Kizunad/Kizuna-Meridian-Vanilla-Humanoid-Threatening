package dev.kizuna.meridian.humanoid.fabric.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.kizuna.meridian.humanoid.fabric.HumanoidApproaches;
import net.minecraft.world.entity.ai.behavior.YieldJobSite;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 别的村民把看上的工位让给同行时，跳过正照类人派的路走着的那位：让给他等于替他认领。 */
@Mixin(YieldJobSite.class)
public abstract class YieldJobSiteMixin {
    @Inject(method = "nearbyWantsJobsite", at = @At("HEAD"), cancellable = true)
    private static void meridian$notOnTheRoad(CallbackInfoReturnable<Boolean> result,
                                              @Local(argsOnly = true) Villager nearby) {
        if (HumanoidApproaches.sent(nearby)) {
            result.setReturnValue(false);
        }
    }
}
