package dev.kizuna.meridian.humanoid.fabric.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import dev.kizuna.meridian.humanoid.fabric.HumanoidApproaches;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.BehaviorUtils;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 正照类人派的路走着的（走来、过路、逃、撤），原版大脑的私事不许改他的去处：没活计的村民看上几十格外一只木桶，
 * 每刻都把走路目标写成那只桶，类人这边每 10 刻才写一次，人就掉头去占工位，永远到不了岗。串门、交换、相亲也走这一处。
 * 只拦走路目标这一样，看向哪儿、看上的工位照旧归原版；不在派路的人一概不碰，路走完、放弃、挨打、人没了当刻就不拦了。
 */
@Mixin(BehaviorUtils.class)
public abstract class BehaviorWalkTargetMixin {
    @WrapWithCondition(method = "setWalkAndLookTargetMemories(Lnet/minecraft/world/entity/LivingEntity;"
            + "Lnet/minecraft/world/entity/ai/behavior/PositionTracker;FI)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/ai/Brain;setMemory"
                    + "(Lnet/minecraft/world/entity/ai/memory/MemoryModuleType;Ljava/lang/Object;)V"))
    private static boolean meridian$keepTheRoad(Brain<?> brain, MemoryModuleType<?> memory, Object value,
                                                @Local(argsOnly = true) LivingEntity body) {
        if (!(body instanceof Mob mob) || !HumanoidApproaches.sent(mob)) {
            return true;
        }
        return memory != MemoryModuleType.WALK_TARGET;
    }
}
