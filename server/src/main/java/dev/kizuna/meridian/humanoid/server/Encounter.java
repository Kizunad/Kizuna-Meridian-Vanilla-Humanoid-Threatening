package dev.kizuna.meridian.humanoid.server;

import java.util.Optional;
import java.util.Set;

/** 一次决策看到的交战处境：双方战力、水平距离、对方来袭打击和自身运动状态。 */
public record Encounter(Fighter self, Fighter opponent, double distance, Optional<Incoming> incoming,
                        Set<Circumstance> circumstances) {
    /** 自身运动与受击状态。 */
    public enum Circumstance {
        LEAPING, ON_GROUND, UNDER_ATTACK, RETREAT_BLOCKED, DEFENSIVE_STRIKE, PURSUED, EXHAUSTED_ARMS
    }

    /** 对方那一式此刻露出的空当和还剩多少毫秒：起手剩到第一次出击，收招剩到收势结束。 */
    public record Opening(Window window, long remainingMillis) {
        public static final Opening NONE = new Opening(Window.NONE, 0);

        /** 没有空当、起手还没出击、出完最后一击在收势。 */
        public enum Window { NONE, WINDUP, RECOVERY }
    }

    /**
     * 对方正在施放的式对我的预报；毫秒都从本次决策起算，剂量比为预计剂量占我最弱存活部位当前 HP。
     * 空当不看那一式可不可被受击打断，截击、加重的式专抓它。
     */
    public record Incoming(long millisUntilHit, long millisUntilWarmupEnd, double doseRatio, Set<Trait> traits,
                           Opening opening) {
        /** 打击范围覆盖我；对方仍在可被僵直打断的起手中。 */
        public enum Trait { COVERS, INTERRUPTIBLE }

        public Incoming {
            // 特征集合只读。
            traits = Set.copyOf(traits);
        }

        public Incoming(long millisUntilHit, long millisUntilWarmupEnd, double doseRatio, Set<Trait> traits) {
            // 没有空当可抓的来袭。
            this(millisUntilHit, millisUntilWarmupEnd, doseRatio, traits, Opening.NONE);
        }

        public boolean has(Trait trait) {
            // 按名字查询单项特征。
            return traits.contains(trait);
        }
    }

    public Encounter {
        // 处境集合只读。
        circumstances = Set.copyOf(circumstances);
    }

    public boolean has(Circumstance circumstance) {
        // 按名字查询单项处境。
        return circumstances.contains(circumstance);
    }
}
