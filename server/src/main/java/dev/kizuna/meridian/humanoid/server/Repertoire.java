package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.humanoid.server.Encounter.Opening;

import java.util.List;
import java.util.Set;

/** 本次决策时可施放的式：冷却、绑定和费用已经通过，只剩战术条件待判。 */
public record Repertoire(List<Strike> strikes, List<Support> supports, Timing timing) {
    /**
     * 打击式：首击毫秒、打击距离、按当前对手估算的受击僵直毫秒（0 表示打不出僵直），
     * 以及目录给首击写的时机。
     */
    public record Strike(String technique, long firstHitMillis, double reach, long staggerMillis, Timed timed) {
        public Strike(String technique, long firstHitMillis, double reach, long staggerMillis) {
            // 没写时机的式。
            this(technique, firstHitMillis, reach, staggerMillis, Timed.NONE);
        }
    }

    /** 首击要抓对方哪个空当（截击抓起手，加重抓收招），以及从起手到打中要多少毫秒；射出去的算上飞行。 */
    public record Timed(Opening.Window window, long landMillis) {
        public static final Timed NONE = new Timed(Opening.Window.NONE, 0);
    }

    /** 目录 ai_hints.support 声明的辅助式；tracked 是补放门槛读本式给予的哪一项状态的剩余。 */
    public record Support(String technique, Role role, int order, Gate gate, long refreshBeforeExpiryMillis,
                          Tracked tracked) { }

    /** 辅助式的触发门槛：到目标或最近威胁的距离范围、真元占容和所绑定肌肉疲劳。 */
    public record Gate(double minimumDistance, double maximumDistance, double minimumQiRatio, Fatigue fatigue,
                       Set<Requirement> requirements) {
        public Gate {
            // 要求集合只读。
            requirements = Set.copyOf(requirements);
        }
    }

    /** 门槛疲劳比与当前疲劳比；疲劳比为 1 减去所绑定肌肉有效力量与基础力量之比。 */
    public record Fatigue(double minimum, double current) { }

    /** 辅助角色：接敌前准备、远离威胁时恢复、取得机动状态。 */
    public enum Role { PREPARE, RECOVER, REPOSITION }

    /** 辅助式的持物要求。 */
    public enum Requirement { MELEE_WEAPON }

    /** 补放门槛读的状态：不读（剩余记 0，门槛总能过）、轻身、附行（C6c SPEC 5.2）。 */
    public enum Tracked { NONE, LIGHT_BODY, INFUSION }

    /**
     * 轻身剩余、自己下一击剩余、走出来袭范围所需毫秒、跃步追击的最小距离。
     * 承接窗口表示当前施放中还能否继续选择打击式；附行剩余是身上五行附伤还剩多久。
     */
    public record Timing(long lightBodyRemainingMillis, long ownNextHitMillis, long exitMillis,
                         double leapMinimumDistance, boolean followUpAvailable, long infusionRemainingMillis) {
        public Timing(long lightBodyRemainingMillis, long ownNextHitMillis, long exitMillis,
                      double leapMinimumDistance) {
            // 旧的纯战术构造器默认没有承接窗口、没有附行，正式读出会显式填充。
            this(lightBodyRemainingMillis, ownNextHitMillis, exitMillis, leapMinimumDistance, false, 0);
        }
    }

    public Repertoire {
        // 候选列表只读。
        strikes = List.copyOf(strikes);
        supports = List.copyOf(supports);
    }
}
