package dev.kizuna.meridian.humanoid.fabric.mixin;

import dev.kizuna.meridian.humanoid.fabric.HumanoidPartingShots;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.control.BodyRotationControl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 远程怪站定瞄准时把身体转正；客户端的身体朝向是自己算的，服务端转了不会传过去，所以改在两端共用的这一处。 */
@Mixin(BodyRotationControl.class)
abstract class BodyRotationSquareUpMixin {
    @Shadow
    @Final
    private Mob mob;

    @Shadow
    private boolean isMoving() {
        throw new AssertionError();
    }

    @Inject(method = "clientTick", at = @At("RETURN"))
    private void meridian$squareUp(CallbackInfo callback) {
        // 走动时原版已经让身体对着走的方向，只管站定。
        if (!isMoving()) {
            HumanoidPartingShots.squareUp(mob);
        }
    }
}
