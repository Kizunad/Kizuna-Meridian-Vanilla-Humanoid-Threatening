package dev.kizuna.meridian.humanoid.server;

/**
 * 战术阈值：来袭应对的时间与剂量门槛、撤退要拉开到的安全距离、有防守式却没退路时站定等对手的距离，
 * 近身打击式起手的最远距离（兵器、拳掌、擒拿一个数，腿法另一个数：腿比手长），以及投掷的远近。
 */
public record TacticRules(Reaction reaction, double safeDistance, double corneredStandDistance,
                          double strikeStartDistance, double kickStartDistance, ThrowRange throwRange) {
    /**
     * 来袭在反应窗口内才考虑躲或抗；打断要求首击比对方起手结束早出余量；
     * 自己的式剩余不超过门槛或预计剂量比低于门槛时硬抗；走出范围要比命中早出躲避余量。
     */
    public record Reaction(long windowMillis, long interruptMarginMillis, long absorbOwnHitMillis,
                           double absorbDoseRatio, long dodgeMarginMillis) { }

    /** 投掷的远近（格）：比 minimum 近先退开再投，比 maximum 远先走近。 */
    public record ThrowRange(double minimum, double maximum) { }

    /** 同一套阈值，撤退只拉开到这么远。 */
    public TacticRules withSafeDistance(double distance) {
        return new TacticRules(reaction, distance, corneredStandDistance, strikeStartDistance, kickStartDistance,
                throwRange);
    }
}
