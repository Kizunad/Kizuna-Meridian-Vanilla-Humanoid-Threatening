package dev.kizuna.meridian.humanoid.fabric.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.kizuna.meridian.humanoid.fabric.HumanoidApproaches;
import net.minecraft.world.entity.ai.behavior.AssignProfessionFromJobSite;
import net.minecraft.world.entity.npc.villager.Villager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 动身前就看上的工位，派着走的路上从它跟前过也不许当场就职；放手以后照原版来。 */
@Mixin(AssignProfessionFromJobSite.class)
public abstract class AssignProfessionFromJobSiteMixin {
    @Inject(method = "lambda$create$2", at = @At("HEAD"), cancellable = true)
    private static void meridian$notOnTheRoad(CallbackInfoReturnable<Boolean> result,
                                              @Local(argsOnly = true) Villager body) {
        if (HumanoidApproaches.sent(body)) {
            result.setReturnValue(false);
        }
    }
}
