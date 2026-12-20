package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidAssessment;
import java.util.EnumSet;
import java.util.Optional;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.npc.villager.Villager;

/** 非村民接入：在原版 GoalSelector 里装最高优先级的移动/朝向 Goal 与目标 Goal，大脑指挥时压过原版 Goal；
 * 同时按配置抬高盯上距离。 */
final class HumanoidGoalAdapter {
    private static final int CONTROL_PRIORITY = -1;
    static final HumanoidMotion.Speeds SPEEDS = new HumanoidMotion.Speeds(1.0, 1.2);

    private HumanoidGoalAdapter() {
        // 只负责装 Goal，状态在 HumanoidMind。
    }

    static void install(Mob mob, HumanoidMind mind, GoalSelector goals, GoalSelector targets) {
        // 每个实体对象只装一次；村民走大脑重定向，不装 Goal，也不选敌。
        if (mind.adapted() || mob instanceof Villager) {
            return;
        }
        goals.addGoal(CONTROL_PRIORITY, new CombatGoal(mob, mind));
        targets.addGoal(CONTROL_PRIORITY, new TargetGoal(mob));
        HumanoidNotice.widen(mob, HumanoidBrain.config().threat());
        mind.markAdapted();
    }

    static void detach(Mob mob, GoalSelector goals, GoalSelector targets) {
        // 个体撤销认领时，停掉先前安装的 Goal，并撤回它们的临时跟踪距离。
        goals.getAvailableGoals().stream().map(WrappedGoal::getGoal).filter(CombatGoal.class::isInstance)
                .toList().forEach(goals::removeGoal);
        targets.getAvailableGoals().stream().map(WrappedGoal::getGoal).filter(TargetGoal.class::isInstance)
                .toList().forEach(targets::removeGoal);
        var range = mob.getAttribute(Attributes.FOLLOW_RANGE);
        if (range != null) {
            range.removeModifier(HumanoidNotice.MODIFIER);
        }
    }

    /** 大脑指挥期间占住移动与朝向，每 tick 执行当前指令。 */
    private static final class CombatGoal extends Goal {
        private final Mob mob;
        private final HumanoidMind mind;
        private final HumanoidPartingShots shots;

        private CombatGoal(Mob mob, HumanoidMind mind) {
            // 与原版移动类 Goal 争同一组控制。
            this.mob = mob;
            this.mind = mind;
            this.shots = new HumanoidPartingShots(mob);
            setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
        }

        @Override
        public boolean canUse() {
            // 大脑给了非原版指令或施放中仍有对手。
            return HumanoidBrain.directing(mob);
        }

        @Override
        public boolean canContinueToUse() {
            // 与开始条件相同，交还原版时立即让出。
            return HumanoidBrain.directing(mob);
        }

        @Override
        public boolean requiresUpdateEveryTick() {
            // 朝向与路径刷新跟随每个实体 tick。
            return true;
        }

        @Override
        public void tick() {
            // 施放中、边退边拉弓时举起武器姿态，随后执行指令；放箭前后几 tick 站住对着人，退路留着，放完接着退。
            boolean turning = partingShot();
            mob.setAggressive(HumanoidTechniqueHost.isCasting(mob) || shots.drawing() || turning);
            if (turning) {
                HumanoidMotion.apply(mob, mind, HumanoidMotion.Directive.FACING, SPEEDS);
                return;
            }
            var returning = returning();
            if (returning.isPresent()) {
                HumanoidMotion.apply(mob, mind, returning.get(), SPEEDS);
                return;
            }
            HumanoidBrain.move(mob, SPEEDS);
        }

        @Override
        public void stop() {
            // 让出控制时收起姿态并停下导航。
            shots.cancel();
            mob.setAggressive(false /* attacking */);
            mob.getNavigation().stop();
        }

        private Optional<HumanoidMotion.Directive> returning() {
            // 退得太远够不着的远程怪走回来一点接着打，不站在够不着的地方干看。
            if (mind.stance() != HumanoidAssessment.Stance.RETREAT || HumanoidTechniqueHost.isCasting(mob)) {
                return Optional.empty();
            }
            double safe = HumanoidPartingShots.tactics(mob, HumanoidBrain.config().response().tactics()).safeDistance();
            return mind.opponent().flatMap(opponent -> shots.returning(opponent, safe));
        }

        private boolean partingShot() {
            // 撤退时边退边射，女巫对敌保持距离时照样投；其余对敌照旧由原版 Goal 或功法出手。
            var opponent = mind.opponent();
            boolean shooting = mind.stance() == HumanoidAssessment.Stance.RETREAT
                    || HumanoidPartingShots.spaced(mind.directive());
            if (!shooting || opponent.isEmpty()) {
                shots.cancel();
                return false;
            }
            return shots.tick(opponent.get());
        }
    }

    /** 有对手时占住目标控制，把原版目标对齐到大脑选的对手。 */
    private static final class TargetGoal extends Goal {
        private final Mob mob;

        private TargetGoal(Mob mob) {
            // 与原版选敌 Goal 争目标控制。
            this.mob = mob;
            setFlags(EnumSet.of(Flag.TARGET));
        }

        @Override
        public boolean canUse() {
            // 大脑有对手时开始。
            return HumanoidBrain.hasOpponent(mob);
        }

        @Override
        public boolean canContinueToUse() {
            // 对手消失时让原版选敌接手。
            return HumanoidBrain.hasOpponent(mob);
        }

        @Override
        public void start() {
            // 开始即对齐一次。
            align();
        }

        @Override
        public void tick() {
            // 换对手时重新对齐。
            align();
        }

        private void align() {
            // 原版目标与大脑对手不同时改写。
            LivingEntity opponent = HumanoidBrain.opponent(mob).orElse(null);
            if (opponent != null && mob.getTarget() != opponent) {
                mob.setTarget(opponent);
            }
        }
    }
}
