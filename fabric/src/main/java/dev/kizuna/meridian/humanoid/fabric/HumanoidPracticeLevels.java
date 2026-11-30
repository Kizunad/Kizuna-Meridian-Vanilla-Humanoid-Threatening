package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import java.util.List;
import net.minecraft.world.entity.LivingEntity;

/** 生人学会的式按出生档位起练：凡人一级、游炁二级、真炁三级。 */
final class HumanoidPracticeLevels {
    static final int MORTAL_LEVEL = 1;
    static final int WANDERING_QI_LEVEL = 2;
    static final int TRUE_QI_LEVEL = 3;

    private HumanoidPracticeLevels() {
        // 纯静态入口。
    }

    static int level(HumanoidTier tier) {
        return switch (tier) {
            case MORTAL -> MORTAL_LEVEL;
            case WANDERING_QI -> WANDERING_QI_LEVEL;
            case TRUE_QI -> TRUE_QI_LEVEL;
        };
    }

    static void start(LivingEntity entity, HumanoidTier tier) {
        // 学完卷后把已学的式补到这一档的起始等级；已经练得更高的不降，凡人一级本来就是起点。
        if (level(tier) == MORTAL_LEVEL) {
            return;
        }
        var service = TechniqueFabric.service();
        List<String> forms = service.known(entity.getUUID()).stream()
                .map(entry -> entry.technique().getId())
                .toList();
        service.raisePractice(entity.getUUID(), forms, level(tier));
    }
}
