package dev.kizuna.meridian.humanoid.server;

/** 脱困的纯计算：拆一块要几下、要多少 tick。 */
public final class EscapeRules {
    private EscapeRules() {
        // 纯函数。
    }

    /**
     * 拆一块要几下：硬度 × 每点硬度要的瓦数 ÷ 双臂爆发（手里是合适工具时爆发乘工具倍率），向上取整，至少一下。
     * 硬度为 0 的（草、花）一下就掉；爆发为 0（双臂废了）拆不动，返回空。
     */
    public static java.util.OptionalInt swings(double hardness, double armWatts, boolean rightTool, EscapeConfig config) {
        if (!(hardness >= 0) || !Double.isFinite(hardness) || !(armWatts > 0) || !Double.isFinite(armWatts)) {
            return java.util.OptionalInt.empty();
        }
        double watts = rightTool ? armWatts * config.toolMultiplier() : armWatts;
        double needed = Math.ceil(hardness * config.wattsPerHardness() / watts);
        if (needed > Integer.MAX_VALUE / config.swingTicks()) {
            return java.util.OptionalInt.empty();
        }
        return java.util.OptionalInt.of(Math.max(1, (int) needed));
    }

    /** 拆一块要多少 tick。 */
    public static int ticks(int swings, EscapeConfig config) {
        return swings * config.swingTicks();
    }
}
