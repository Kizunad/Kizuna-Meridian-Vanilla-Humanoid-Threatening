package dev.kizuna.meridian.humanoid.fabric;

import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.world.entity.LivingEntity;

/**
 * 活动（出招、守式、附属改账）放出的元还给所在区域。
 *
 * <p>提交活动时身体只把这份元攒着，这里每 {@link #PERIOD_TICKS} 刻合成一笔释放交出去：区域本来就按 30 秒的窗口入账，
 * 每出一招写一次账本没有意义。实体存盘前、停住年龄、换维度前也交一次，所以 NBT 里从来没有攒着没交的元；
 * 永久退场时由 {@link HumanoidFabric} 和身体剩余库存合成一笔。
 */
public final class HumanoidActivityReleases {
    static final int PERIOD_TICKS = 100;
    private static final Map<LivingEntity, HumanoidBodyState> HOLDING = new IdentityHashMap<>();
    private static long ticks;

    private HumanoidActivityReleases() { }

    /** 身体绑到实体上时接上；绑定前（读档恢复途中）已经攒下的当场登记。 */
    public static void bind(LivingEntity entity, HumanoidBodyState body) {
        body.onActivityRelease(() -> HOLDING.put(entity, body));
    }

    static void tick() {
        if (++ticks % PERIOD_TICKS != 0) {
            return;
        }
        for (var entry : new IdentityHashMap<>(HOLDING).entrySet()) {
            // 已移除的实体在移除时交过了，身体里不会再有攒着的。
            if (!entry.getKey().isRemoved()) {
                flush(entry.getKey(), entry.getValue());
            }
        }
        HOLDING.clear();
    }

    static void flush(LivingEntity entity, HumanoidBodyState body) {
        HumanoidFabric.enqueueRelease(entity, body.takeActivityRelease());
    }

    static void clear() {
        HOLDING.clear();
        ticks = 0;
    }
}
