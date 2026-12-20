package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.Anatomy;
import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.human.server.HumanContent;
import dev.kizuna.meridian.protocol.AddonProtobuf;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.world.entity.Mob;

/**
 * 挨打反应剪辑的播放倍率：剪辑按利索的成人原速做，体弱、疲惫、带伤的只往慢里播。
 * <p>
 * 倍率 = 腿部爆发比 ×（1 − 0.5 × 腿部疲劳比）× 腿部伤势比，夹在 [{@link #SLOWEST}, 1]。
 * 腿部爆发比是这具身体腿部肌肉（{@code human:leg_muscle}）的基础爆发功率合计，比正式人体模板的同一合计；
 * 疲劳比是腿部肌肉疲劳占疲劳容量的平均；伤势比是腿部肌肉所在部位（臀、大腿、小腿）里血量比最低的一处。
 * 逃跑的移动速度另由 {@link HumanoidTempo} 按同一身体投影到原版移动属性，这里只管剪辑。
 */
final class HumanoidReactionTempo {
    /** 最慢放到原速的这么多：再慢剪辑就成了慢镜头，看不出是挨了打的急反应。 */
    static final double SLOWEST = 0.6;
    private static final double FATIGUE_WEIGHT = 0.5;
    private static double referenceLegWatts;

    private HumanoidReactionTempo() {
        // 纯函数。
    }

    /** 公式本身：三个比各自先夹进 [0,1]（爆发比只截上限以外不放大），乘积再夹进 [SLOWEST, 1]。 */
    static float rate(double burstRatio, double fatigueRatio, double injuryRatio) {
        double burst = finite(burstRatio, 1);
        double fatigue = clamp01(finite(fatigueRatio, 0));
        double injury = clamp01(finite(injuryRatio, 1));
        double rate = Math.max(0, burst) * (1 - FATIGUE_WEIGHT * fatigue) * injury;
        return (float) Math.max(SLOWEST, Math.min(1, rate));
    }

    /** 按这具身体算；没有腿部肌肉的（不是人形构型）按原速。 */
    static float rate(BodySnapshot body) {
        var legs = body.structure().tissues().stream()
                .filter(tissue -> tissue.tags().stream()
                        .anyMatch(tag -> tag.value().equals(HumanoidFighters.LEG_MUSCLE)))
                .toList();
        if (legs.isEmpty()) {
            return 1;
        }
        double watts = legs.stream().mapToDouble(tissue -> tissue.capacity().burstWatts()).sum();
        Map<String, Double> fatigue = new HashMap<>();
        body.tissueStates().forEach(state -> fatigue.put(state.id().value(), state.fatigue()));
        double tired = legs.stream()
                .mapToDouble(tissue -> tissue.fatigueCapacity() <= 0 ? 0
                        : fatigue.getOrDefault(tissue.id().value(), 0.0) / tissue.fatigueCapacity())
                .average().orElse(0);
        Set<String> parts = legs.stream().map(tissue -> tissue.partId().value()).collect(Collectors.toSet());
        Map<String, Double> maximum = body.structure().parts().stream()
                .collect(Collectors.toMap(part -> part.id().value(), Anatomy.PartDefinition::maxHp));
        double injury = body.partStates().stream()
                .filter(part -> parts.contains(part.id().value()) && maximum.getOrDefault(part.id().value(), 0.0) > 0)
                .mapToDouble(part -> part.hp() / maximum.get(part.id().value()))
                .min().orElse(1);
        return rate(watts / referenceLegWatts(), tired, injury);
    }

    /** 按实体已提交的身体算；还没有身体或已死的按原速（死了也不会再播反应）。 */
    static float rate(Mob mob) {
        var message = VanillaDamageFabric.existingMobBody(mob);
        if (message.isEmpty() || message.get().getVitality().getDead()) {
            return 1;
        }
        return rate(BodyProtobuf.fromMessage(message.get()));
    }

    /** 正式人体模板里腿部肌肉的基础爆发功率合计：健壮成人的参考值。 */
    static synchronized double referenceLegWatts() {
        if (referenceLegWatts <= 0) {
            var structure = AddonProtobuf.decodeBundle(HumanContent.payload()).getTemplates(0).getStructure();
            referenceLegWatts = structure.getTissuesList().stream()
                    .filter(tissue -> tissue.getTagsList().contains(HumanoidFighters.LEG_MUSCLE))
                    .mapToDouble(tissue -> tissue.getCapacity().getBurstWatts())
                    .sum();
            if (!(referenceLegWatts > 0)) {
                throw new IllegalStateException("人体模板里没有带爆发功率的腿部肌肉");
            }
        }
        return referenceLegWatts;
    }

    private static double clamp01(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private static double finite(double value, double fallback) {
        return Double.isFinite(value) ? value : fallback;
    }
}
