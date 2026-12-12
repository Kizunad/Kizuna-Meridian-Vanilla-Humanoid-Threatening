package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidBrainConfig.GazeRules;
import dev.kizuna.meridian.technique.fabric.world.TechniquePlacementScope;
import dev.kizuna.meridian.technique.fabric.world.TechniquePlacementScope.Lean;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Placement;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueDefinition;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueEffect;
import java.util.Optional;
import java.util.SplittableRandom;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;

/** 出分高低落点的式时往哪看：落点按出手那一刻的俯仰定，生物和玩家走同一个判定，所以要自己平视、低头或抬头。 */
final class HumanoidGaze {
    private HumanoidGaze() {
        // 每一次施放看哪一档只由施放号决定，不另存状态。
    }

    static Optional<Vec3> aim(Mob mob, LivingEntity target) {
        // 没在施放、或这一式不分高低时为空，照原样看对手。
        var placement = HumanoidTechniqueHost.activeDefinition(mob).flatMap(HumanoidGaze::placement);
        var cast = HumanoidTechniqueHost.activeCast(mob);
        if (placement.isEmpty() || cast.isEmpty()) {
            return Optional.empty();
        }
        Lean lean = lean(placement.get(), cast.get().getRequest().getCastId(),
                HumanoidBrain.config().response().gaze());
        return Optional.of(TechniquePlacementScope.gazePoint(mob, target, lean));
    }

    static Optional<Placement> placement(TechniqueDefinition definition) {
        // 这一式第一处写了落点的打击；一式里各击的落点是同一套。
        return definition.getEffectsList().stream()
                .map(HumanoidGaze::placement)
                .filter(placement -> !placement.getMain().isEmpty())
                .findFirst();
    }

    private static Placement placement(TechniqueEffect effect) {
        // 兵器击和肢击两处能写落点。
        return switch (effect.getOperationCase()) {
            case WEAPON_STRIKE -> effect.getWeaponStrike().getPlacement();
            case LIMB_STRIKE -> effect.getLimbStrike().getPlacement();
            default -> Placement.getDefaultInstance();
        };
    }

    static Lean lean(Placement placement, String castId, GazeRules rules) {
        // 同一次施放从头到尾看同一处；式上没写低处、高处的，抽到了也平视。
        // 用会打散种子的 SplittableRandom：java.util.Random 对相邻种子的第一个数几乎一样，连号施放会总抽同一档。
        double roll = new SplittableRandom(castId.hashCode()).nextDouble();
        if (roll < rules.lowChance()) {
            return placement.getLow().isEmpty() ? Lean.LEVEL : Lean.LOW;
        }
        if (roll < rules.lowChance() + rules.highChance()) {
            return placement.getHigh().isEmpty() ? Lean.LEVEL : Lean.HIGH;
        }
        return Lean.LEVEL;
    }
}
