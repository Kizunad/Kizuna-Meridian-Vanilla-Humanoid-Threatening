package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.protocol.pb.BodyMessages.PartDefinition;
import dev.kizuna.meridian.vanilla.fabric.IncomingDamage;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import net.minecraft.world.damagesource.DamageTypes;

/**
 * 掉进虚空的死法和原版一个节奏：原版每半秒扣掉满血 20 点里的 4 点。身体的总量远不止 20，照搬点数要拖上半分钟，
 * 所以按比例折成身体总量的同样一份。玩家和类人走同一条；{@code /kill} 是另一种来源，不经这里。
 */
final class VoidPace {
    private static final double VANILLA_FULL_HP = 20;

    private VoidPace() { }

    static void register() {
        IncomingDamage.register(VoidPace::multiplier);
    }

    private static double multiplier(IncomingDamage hit) {
        if (!hit.provider().source().is(DamageTypes.FELL_OUT_OF_WORLD)) {
            return 1;
        }
        return VanillaDamageFabric.inspectBody(hit.target())
                .map(body -> body.getStructure().getPartsList().stream().mapToDouble(PartDefinition::getMaxHp).sum()
                        / VanillaDamageFabric.bodyHp(VANILLA_FULL_HP))
                .orElse(1.0);
    }
}
