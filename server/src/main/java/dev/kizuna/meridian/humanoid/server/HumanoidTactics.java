package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.humanoid.server.Decision.Action;
import dev.kizuna.meridian.humanoid.server.Encounter.Circumstance;
import dev.kizuna.meridian.humanoid.server.Encounter.Incoming;
import dev.kizuna.meridian.humanoid.server.Encounter.Opening;
import dev.kizuna.meridian.humanoid.server.HumanoidAssessment.Stance;
import dev.kizuna.meridian.humanoid.server.Repertoire.Role;
import dev.kizuna.meridian.humanoid.server.Repertoire.Strike;
import dev.kizuna.meridian.humanoid.server.Repertoire.Support;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;

/** 交战战术：先应对来袭打击，再按对敌或撤退选择准备、突击、拉扯、出手或走开；只认目录字段，不认功法 ID。 */
public final class HumanoidTactics {
    private static final Set<Role> ENGAGE_SUPPORT = EnumSet.of(Role.PREPARE, Role.REPOSITION);
    private static final Set<Role> RETREAT_SUPPORT = EnumSet.of(Role.REPOSITION);
    private static final Set<Role> RECOVER_SUPPORT = EnumSet.of(Role.RECOVER);

    private HumanoidTactics() {
        // 纯函数集合，不持有实体或随机源。
    }

    public static Decision decide(Encounter encounter, Stance stance, Repertoire repertoire, TacticRules rules) {
        // 飞行中不改主意；来袭应对优先，普通施放冻结技法通道。
        // 承接窗口允许继续选式。
        if (encounter.has(Circumstance.LEAPING)) {
            return Decision.of(Action.HOLD, "跃步飞行中");
        }
        Optional<Decision> response = respond(encounter, stance, repertoire, rules.reaction());
        if (response.isPresent()) {
            return response.get();
        }
        if (encounter.self().has(Fighter.Means.CASTING) && !repertoire.timing().followUpAvailable()) {
            return Decision.of(Action.HOLD, "施放中");
        }
        if (stance == Stance.RETREAT) {
            return retreat(encounter, repertoire, rules);
        }
        return engage(encounter, repertoire);
    }

    public static Decision idle(Fighter self, Repertoire repertoire) {
        // 没有威胁时只考虑恢复式，否则把控制交还原版日常。
        return support(self, repertoire, RECOVER_SUPPORT, OptionalDouble.empty())
                .map(chosen -> Decision.cast(Action.RECOVER, chosen.technique(), "无威胁且疲劳达门槛，施放恢复式"))
                .orElseGet(() -> Decision.of(Action.RELEASE, "无威胁"));
    }

    public static boolean ready(Support support, Fighter self, OptionalDouble distance, long trackedRemainingMillis) {
        // 距离、真元、疲劳与持物逐项比较；无威胁时不比距离；
        // 本式给予的状态（轻身、附行）剩余不超过补放提前量才放，不读状态的式剩余记 0。
        var gate = support.gate();
        if (distance.isPresent() && !within(distance.getAsDouble(), gate)) {
            return false;
        }
        if (self.condition().qiRatio() < gate.minimumQiRatio()
                || gate.fatigue().current() < gate.fatigue().minimum()) {
            return false;
        }
        if (gate.requirements().contains(Repertoire.Requirement.MELEE_WEAPON)
                && !self.has(Fighter.Means.MELEE_WEAPON)) {
            return false;
        }
        return trackedRemainingMillis <= support.refreshBeforeExpiryMillis();
    }

    private static boolean within(double distance, Repertoire.Gate gate) {
        // 距离落在门槛闭区间内。
        return distance >= gate.minimumDistance() && distance <= gate.maximumDistance();
    }

    private static Optional<Decision> respond(Encounter encounter, Stance stance, Repertoire repertoire,
                                              TacticRules.Reaction reaction) {
        // 对敌时先找能断掉对方起手的式，再找能抓对方收招的式；覆盖我的来袭进入反应窗口后再判断抗或躲。
        if (encounter.incoming().isEmpty()) {
            return Optional.empty();
        }
        Incoming incoming = encounter.incoming().get();
        boolean casting = encounter.self().has(Fighter.Means.CASTING);
        boolean defending = encounter.has(Circumstance.RETREAT_BLOCKED)
                || encounter.has(Circumstance.DEFENSIVE_STRIKE);
        if (!casting && canStrike(encounter) && (stance == Stance.ENGAGE || defending)) {
            Optional<Decision> interrupt = interrupt(encounter.distance(), incoming, repertoire.strikes(), reaction);
            if (interrupt.isPresent()) {
                if (stance == Stance.RETREAT) {
                    return Optional.of(interrupt.get().withMovement(Decision.Movement.RETREAT));
                }
                return interrupt;
            }
        }
        if (!casting && canStrike(encounter) && stance == Stance.ENGAGE) {
            Optional<Decision> punish = punish(encounter.distance(), incoming, repertoire.strikes(), reaction);
            if (punish.isPresent()) {
                return punish;
            }
        }
        long hit = incoming.millisUntilHit();
        if (!incoming.has(Incoming.Trait.COVERS) || hit > reaction.windowMillis()) {
            return Optional.empty();
        }
        long ownHit = repertoire.timing().ownNextHitMillis();
        if (casting && ownHit <= reaction.absorbOwnHitMillis()) {
            return Optional.of(Decision.of(Action.ABSORB, format("自己的式 %d ms 后先命中，硬抗", ownHit)));
        }
        if (incoming.doseRatio() < reaction.absorbDoseRatio()) {
            return Optional.of(Decision.of(Action.ABSORB, format("预计剂量比 %.2f 偏小，硬抗", incoming.doseRatio())));
        }
        long exit = repertoire.timing().exitMillis();
        if (exit < hit - reaction.dodgeMarginMillis()) {
            return Optional.of(Decision.of(Action.DODGE, format("来袭 %d ms 后命中，%d ms 可走出范围", hit, exit)));
        }
        return Optional.of(Decision.of(Action.ABSORB, format("来袭 %d ms 后命中，来不及走出范围，硬抗", hit)));
    }

    private static Optional<Decision> interrupt(double distance, Incoming incoming, List<Strike> strikes,
                                                TacticRules.Reaction reaction) {
        // 能造成僵直的式只断得了可被受击打断的起手；写了截击的式不管对方可不可打断，只要赶在第一击之前打中。
        // 两种都取首击最快者。
        return strikes.stream()
                .filter(strike -> distance <= strike.reach())
                .filter(strike -> staggersInTime(strike, incoming, reaction)
                        || catches(strike, Opening.Window.WINDUP, incoming.opening(), reaction))
                .min(Comparator.comparingLong(Strike::firstHitMillis))
                .map(strike -> Decision.cast(Action.INTERRUPT, strike.technique(),
                        format("对方起手剩余 %d ms 可打断，%s 首击 %d ms 先到", windupLeft(incoming),
                                strike.technique(), strike.firstHitMillis())));
    }

    private static boolean staggersInTime(Strike strike, Incoming incoming, TacticRules.Reaction reaction) {
        // 打得出受击僵直，首击加余量早于对方起手结束。
        return incoming.has(Incoming.Trait.INTERRUPTIBLE) && strike.staggerMillis() > 0
                && strike.firstHitMillis() < incoming.millisUntilWarmupEnd() - reaction.interruptMarginMillis();
    }

    private static boolean catches(Strike strike, Opening.Window window, Opening opening,
                                   TacticRules.Reaction reaction) {
        // 这一式专抓这种空当，而且打中的时刻加余量还在空当里。
        return strike.timed().window() == window && opening.window() == window
                && strike.timed().landMillis() < opening.remainingMillis() - reaction.interruptMarginMillis();
    }

    private static long windupLeft(Incoming incoming) {
        // 写进理由的剩余毫秒：有起手空当时按第一击算，否则按起手阶段算。
        if (incoming.opening().window() == Opening.Window.WINDUP) {
            return incoming.opening().remainingMillis();
        }
        return incoming.millisUntilWarmupEnd();
    }

    private static Optional<Decision> punish(double distance, Incoming incoming, List<Strike> strikes,
                                             TacticRules.Reaction reaction) {
        // 对方出完最后一击正在收势：用写了加重的式里最快打中的一式。
        return strikes.stream()
                .filter(strike -> distance <= strike.reach())
                .filter(strike -> catches(strike, Opening.Window.RECOVERY, incoming.opening(), reaction))
                .min(Comparator.comparingLong(strike -> strike.timed().landMillis()))
                .map(strike -> Decision.cast(Action.STRIKE, strike.technique(),
                        format("对方收招还剩 %d ms，%s %d ms 打中", incoming.opening().remainingMillis(),
                                strike.technique(), strike.timed().landMillis())));
    }

    private static Decision retreat(Encounter encounter, Repertoire repertoire, TacticRules rules) {
        // 被逼住或有近身防守式时先反击；仍有退路才用轻身和机动式拉开；
        // 腿力不够出腿的不跃步、也不放机动式，只走开或横让，跃步要付腿上的功，越跃腿力越回不来。
        var distance = OptionalDouble.of(encounter.distance());
        Fighter self = encounter.self();
        if (canStrike(encounter) && (encounter.has(Circumstance.RETREAT_BLOCKED)
                || encounter.has(Circumstance.DEFENSIVE_STRIKE) || encounter.has(Circumstance.PURSUED))) {
            boolean withinReach = repertoire.strikes().stream()
                    .anyMatch(strike -> encounter.distance() <= strike.reach());
            if (withinReach) {
                return Decision.of(Action.STRIKE, "退避受阻或追兵近身，施放防守反击")
                        .withMovement(Decision.Movement.RETREAT);
            }
        }
        if (encounter.has(Circumstance.RETREAT_BLOCKED)) {
            return cornered(encounter, repertoire, distance, rules);
        }
        if (encounter.distance() >= rules.safeDistance()) {
            return support(self, repertoire, RECOVER_SUPPORT, distance)
                    .map(chosen -> Decision.cast(Action.RECOVER, chosen.technique(), "已拉开到安全距离，施放恢复式"))
                    .orElseGet(() -> Decision.of(Action.HOLD, "已拉开到安全距离"));
        }
        if (self.has(Fighter.Means.WEAK_LEGS)) {
            return Decision.of(Action.RETREAT, "腿力不够出腿，不跃步，走开等腿力回来");
        }
        if (repertoire.timing().lightBodyRemainingMillis() > 0 && encounter.has(Circumstance.ON_GROUND)) {
            return Decision.of(Action.KITE, "轻身在身，背向跃步拉开");
        }
        return support(self, repertoire, RETREAT_SUPPORT, distance)
                .map(chosen -> Decision.cast(Action.PREPARE, chosen.technique(), "施放机动式以便拉开"))
                .orElseGet(() -> Decision.of(Action.RETREAT, "走开拉开距离"));
    }

    private static Decision cornered(Encounter encounter, Repertoire repertoire, OptionalDouble distance,
                                     TacticRules rules) {
        // 没有可达退路时，先用满足目录距离的恢复式；原版攻击者随后自卫，不能永远朝墙走；
        // 会防守式的转身迎敌，等对手进身前距离再出腿；学会了但腿力没过门槛、腿法都在冷却或眼下用不上的
        // （对手贴在身后又不会尥蹶、被围时扫堂在冷却），短退点和贴墙横让的点都找不到才走到这里，原地转身等着。
        var recovery = support(encounter.self(), repertoire, RECOVER_SUPPORT, distance);
        if (recovery.isPresent()) {
            return Decision.cast(Action.RECOVER, recovery.get().technique(), "无可达退路，利用间隙恢复");
        }
        if (encounter.self().has(Fighter.Means.VANILLA_OFFENSE)
                && !encounter.has(Circumstance.EXHAUSTED_ARMS)) {
            return Decision.of(Action.APPROACH, "无可达退路，交还原版攻击自卫");
        }
        if (encounter.self().has(Fighter.Means.CASTABLE_DEFENSE)) {
            return standGround(encounter.distance(), rules);
        }
        if (encounter.self().has(Fighter.Means.KNOWN_DEFENSE)) {
            return Decision.of(Action.HOLD, "无可达退路，防守腿法未就绪，转身等待")
                    .withMovement(Decision.Movement.FACE);
        }
        return Decision.of(Action.HOLD, "无可达退路，等待防守式可用");
    }

    private static Decision standGround(double distance, TacticRules rules) {
        // 防守腿法要对手在身前近处才放：已在安全距离外不往回走，远于站定距离就迎上去，近了站住并转身面向对手。
        if (distance >= rules.safeDistance()) {
            return Decision.of(Action.HOLD, "无可达退路，已在安全距离外");
        }
        if (distance > rules.corneredStandDistance()) {
            return Decision.of(Action.APPROACH, format("无可达退路，迎上去到 %.1f 格内反击",
                    rules.corneredStandDistance()));
        }
        return Decision.of(Action.HOLD, "无可达退路，站定等对手进防守式距离").withMovement(Decision.Movement.FACE);
    }

    private static boolean canStrike(Encounter encounter) {
        // 双臂虚脱禁止一般进攻，仍可使用已通过腿力门槛的防守腿法。
        return !encounter.has(Circumstance.EXHAUSTED_ARMS)
                || encounter.has(Circumstance.DEFENSIVE_STRIKE);
    }

    private static Decision engage(Encounter encounter, Repertoire repertoire) {
        // 未挨打时按顺序补准备与机动式；持近战武器且轻身在身、在打击距离外就突击；进入打击距离才出手。
        double distance = encounter.distance();
        Fighter self = encounter.self();
        if (!encounter.has(Circumstance.UNDER_ATTACK)) {
            Optional<Support> prepare = support(self, repertoire, ENGAGE_SUPPORT, OptionalDouble.of(distance));
            if (prepare.isPresent()) {
                return Decision.cast(Action.PREPARE, prepare.get().technique(), "接敌前准备");
            }
        }
        double reach = repertoire.strikes().stream().mapToDouble(Strike::reach).max().orElse(0);
        var timing = repertoire.timing();
        if (timing.lightBodyRemainingMillis() > 0 && encounter.has(Circumstance.ON_GROUND)
                && self.has(Fighter.Means.MELEE_WEAPON) && distance > reach
                && distance >= timing.leapMinimumDistance()) {
            return Decision.of(Action.ASSAULT, format("轻身在身，距离 %.1f 格，跃步突击", distance));
        }
        if (distance <= reach) {
            return Decision.of(Action.STRIKE, format("%.1f 格内有打击式", reach));
        }
        return Decision.of(Action.APPROACH, "接近目标");
    }

    private static Optional<Support> support(Fighter self, Repertoire repertoire, Set<Role> roles,
                                             OptionalDouble distance) {
        // 按 order 从小到大取第一项门槛满足的辅助式。
        var timing = repertoire.timing();
        return repertoire.supports().stream()
                .filter(candidate -> roles.contains(candidate.role()))
                .filter(candidate -> ready(candidate, self, distance, trackedRemaining(candidate, timing)))
                .min(Comparator.comparingInt(Support::order));
    }

    private static long trackedRemaining(Support support, Repertoire.Timing timing) {
        // 补放门槛读本式给予的那项状态；不读状态的式记 0，任何提前量都过。
        return switch (support.tracked()) {
            case NONE -> 0;
            case LIGHT_BODY -> timing.lightBodyRemainingMillis();
            case INFUSION -> timing.infusionRemainingMillis();
        };
    }

    private static String format(String pattern, Object... values) {
        // 理由文本与区域设置无关。
        return String.format(Locale.ROOT, pattern, values);
    }
}
