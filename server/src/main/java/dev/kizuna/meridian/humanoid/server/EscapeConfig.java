package dev.kizuna.meridian.humanoid.server;

/**
 * 脱困参数（meridian-humanoid-escape.toml）。谁在考虑脱困、多久看一次、怎么算卡住、拆块用几下、冷却和全服预算。
 *
 * @param recentHurtTicks       挨打后多少 tick 内算「急」
 * @param checkIntervalTicks    每只多久看一次（按实体编号错开）
 * @param stuckDistance         两次检查之间水平位移小于这个格数、导航又说走不通，记一次失败
 * @param stuckChecks           连续几次失败才算卡住
 * @param stuckCacheTicks       判过「没卡住」或「拆不了」以后多久不再判
 * @param closeEnough           离目标这么近、又看得见，就不算卡住（够得着了）
 * @param detourAngleDegrees    绕路点偏离目标方向的角度
 * @param detourDistance        绕路点离自己的格数
 * @param maxProbeBlocks        沿通往目标的直线最多往前看几格找挡路的那一列
 * @param maxBlocksPerColumn    一列最多拆几块
 * @param wattsPerHardness      每 1 点方块硬度要多少瓦的双臂爆发才能一下拆掉
 * @param swingTicks            每下多少 tick
 * @param toolMultiplier        手里是合适工具时爆发乘这个数
 * @param breachToTarget       自己没被围住、只是到不了目标时，绕不过是否也拆（默认拆；关掉只绕）
 * @param breachMaxRise        目标比自己高出多少格以内才为进去而拆（更高的拆了也上不去）
 * @param perMobCooldownTicks   每只拆完一列后歇多久
 * @param globalBudgetPerTick   全服每 tick 最多开始几次拆块
 */
public record EscapeConfig(int recentHurtTicks, int checkIntervalTicks, double stuckDistance, int stuckChecks,
                           int stuckCacheTicks, double closeEnough, double detourAngleDegrees,
                           double detourDistance, int maxProbeBlocks, int maxBlocksPerColumn,
                           double wattsPerHardness, int swingTicks, double toolMultiplier,
                           boolean breachToTarget, double breachMaxRise, int perMobCooldownTicks, int globalBudgetPerTick) {
    private static final int MAX_TICKS = 72_000;
    private static final int MAX_PROBE = 16;
    private static final int MAX_COLUMN = 4;
    private static final double MAX_DISTANCE = 64;
    private static final double MAX_ANGLE = 180;
    private static final double MAX_MULTIPLIER = 100;
    private static final int MAX_BUDGET = 1_000;

    public EscapeConfig {
        if (!ticks(recentHurtTicks) || !ticks(checkIntervalTicks) || !ticks(stuckCacheTicks)
                || !ticks(swingTicks) || perMobCooldownTicks < 0 || perMobCooldownTicks > MAX_TICKS
                || stuckChecks < 1 || stuckChecks > MAX_PROBE
                || !between(stuckDistance, 0, MAX_DISTANCE) || !between(closeEnough, 0, MAX_DISTANCE)
                || !between(detourAngleDegrees, 0, MAX_ANGLE) || !between(detourDistance, 1, MAX_DISTANCE)
                || maxProbeBlocks < 1 || maxProbeBlocks > MAX_PROBE
                || maxBlocksPerColumn < 1 || maxBlocksPerColumn > MAX_COLUMN
                || !Double.isFinite(wattsPerHardness) || wattsPerHardness <= 0
                || !between(toolMultiplier, 1, MAX_MULTIPLIER)
                || !between(breachMaxRise, 0, MAX_DISTANCE)
                || globalBudgetPerTick < 0 || globalBudgetPerTick > MAX_BUDGET) {
            throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 脱困参数越界");
        }
    }

    private static boolean ticks(int value) {
        return value >= 1 && value <= MAX_TICKS;
    }

    private static boolean between(double value, double minimum, double maximum) {
        return Double.isFinite(value) && value >= minimum && value <= maximum;
    }
}
