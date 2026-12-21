package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.TacticRules;
import dev.kizuna.meridian.technique.fabric.world.TechniqueLeapAccess;
import java.util.Optional;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.CrossbowAttackMob;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 撤退中的远程怪边退边射。撤退时大脑占着移动和朝向，原版的弓、弩、投药 Goal 要的是同一组控制，整段撤退都轮不到；
 * 所以由占着控制的一方接着拉弓、上弦、投药：脚下照旧沿退路走，临放手前几 tick 站住转身，放完接着退，
 * 退到安全距离以后站着照样射。投药的女巫对敌时也归这里：贴脸先退开几格再投。伤害、弹道和手能不能用，都走生物自己的原版射击入口。
 */
public final class HumanoidPartingShots {
    /** 拉满弓要的 tick，同原版骷髅。 */
    private static final int DRAW_TICKS = 20;
    /** 放手前站住转身的 tick：转过半圈要六 tick，再留几 tick 给客户端把位置和朝向追上来。 */
    private static final int TURN_TICKS = 10;
    /** 放手后再站这么多 tick：客户端的位置和朝向要晚几 tick 才到，马上走开的话，看上去是侧着身子放的箭。 */
    private static final int SETTLE_TICKS = 6;
    /** 站着瞄准时身体每 tick 最多朝头的方向转这么多度，同视线控制。 */
    private static final float BODY_TURN_SPEED = 30;
    /** 两箭之间的等待，同原版骷髅：困难 20，其余 40。 */
    private static final int BOW_INTERVAL = 40;
    private static final int HARD_BOW_INTERVAL = 20;
    /** 弩上好弦到放手的等待，同原版：20 加上最多 20 的随机。 */
    private static final int CROSSBOW_AIM_TICKS = 20;
    /** 女巫两次投药之间的等待，同原版；开始撤退后的第一瓶先等这么久，不一转身就脱手。 */
    private static final int THROW_INTERVAL = 60;
    private static final int THROW_WINDUP = 20;
    /** 再远就不射：取它自己的跟踪距离，但掠夺者那样盯得很远的不超过这么多格。 */
    private static final double MAXIMUM_RANGE = 20;
    /** 走回来时进到射程里这么多格再停，免得停在边上来回够不着。 */
    private static final double RETURN_MARGIN = 1;
    /** 贴脸退开时比投掷最近距离多退这么多格：寻路差一格就算走到，只多退一格会停在线内。 */
    private static final double CLOSE_MARGIN = 2;
    /** 贴得太近、想退又退不开时，拖这么多 tick 就照投，不站着挨打。 */
    private static final int CLOSE_PATIENCE = 40;
    private static final int UNSET = -1;

    private enum Weapon { BOW, CROSSBOW, THROWN, NONE }

    private final Mob mob;
    /** 这个实体 tick 以前不射下一发；大脑中途交还控制再拿回来，不重新起算。 */
    private int readyAt = UNSET;
    private int settledAt = UNSET;
    /** 对手贴在投掷最近距离以内、自己又能走的时候，连着退了多少 tick；出招、喝药、交还原版都会断开重数。 */
    private int closeTicks;
    private int closeAt = UNSET;
    private boolean drawing;

    HumanoidPartingShots(Mob mob) {
        // 每只一个，跟着占控制的 Goal 活。
        this.mob = mob;
    }

    boolean drawing() {
        // 正在拉弓或上弦，用来举起武器姿态。
        return drawing;
    }

    /** 撤退中每 tick 调一次；返回 true 表示这一 tick 要站住、转身对着对手。 */
    boolean tick(LivingEntity opponent) {
        Weapon weapon = weapon(mob);
        if (weapon == Weapon.NONE || !clear(opponent)) {
            cancel();
            return false;
        }
        if (mob.tickCount < settledAt) {
            return true;
        }
        return switch (weapon) {
            case BOW -> bow(opponent);
            case CROSSBOW -> crossbow(opponent);
            case THROWN -> thrown(opponent);
            case NONE -> false;
        };
    }

    void cancel() {
        // 放下拉到一半的弓弩；不是这里拉的不动。
        if (!drawing) {
            return;
        }
        drawing = false;
        mob.stopUsingItem();
        if (mob instanceof CrossbowAttackMob shooter) {
            shooter.setChargingCrossbow(false /* charging */);
        }
    }

    static boolean armed(Mob mob) {
        // 手里是弓、弩，或者是会投药的女巫。
        return weapon(mob) != Weapon.NONE;
    }

    /**
     * 举着弓弩或正要投药、脚下站定的怪，身体跟着头转正；两端都跑。原版站定时身体只跟到头的 75 度以内，
     * 要等头稳住 10 到 20 tick 才转正，停步几 tick 就放箭的怪在客户端看上去是侧着身子放的。
     */
    public static void squareUp(Mob mob) {
        if (mob.isAggressive() && armed(mob)) {
            mob.yBodyRot = Mth.approachDegrees(mob.yBodyRot, mob.yHeadRot, BODY_TURN_SPEED);
        }
    }

    private void released() {
        // 刚放手：收势站一会儿。
        settledAt = mob.tickCount + SETTLE_TICKS;
    }

    private static Weapon weapon(Mob mob) {
        // 看手里的东西，不按物种列；空手能投的只有女巫。
        if (!(mob instanceof RangedAttackMob)) {
            return Weapon.NONE;
        }
        if (mob.isHolding(Items.BOW)) {
            return Weapon.BOW;
        }
        if (mob instanceof CrossbowAttackMob && mob.isHolding(Items.CROSSBOW)) {
            return Weapon.CROSSBOW;
        }
        return mob instanceof Witch ? Weapon.THROWN : Weapon.NONE;
    }

    /** 投药瓶的撤退只拉开到瓶子泼得到的地方；别的怪照配置的安全距离。 */
    static TacticRules tactics(Mob mob, TacticRules rules) {
        double reach = rules.throwRange().maximum() - RETURN_MARGIN;
        return weapon(mob) == Weapon.THROWN && reach > 0 && reach < rules.safeDistance()
                ? rules.withSafeDistance(reach) : rules;
    }

    private static TacticRules.ThrowRange throwRange() {
        return HumanoidBrain.config().response().tactics().throwRange();
    }

    /** 女巫对敌、看得见对手时站的距离带：贴脸退开、远了走近，带里站着投；别的怪和看不见时为空，照旧交还原版。 */
    static Optional<HumanoidMotion.Directive> spacing(Mob mob, LivingEntity opponent) {
        if (weapon(mob) != Weapon.THROWN || !mob.getSensing().hasLineOfSight(opponent)) {
            return Optional.empty();
        }
        return Optional.of(spacing());
    }

    /** 撤退时靠投掷还手的（女巫）：撤退里不为防守式站住迎上去。 */
    static boolean throwsWhileRetreating(Mob mob) {
        return weapon(mob) == Weapon.THROWN;
    }

    /** 正守着上面那条距离带，对手也还活着、看得见、不是自己人：可以接着守。 */
    static boolean keepsSpacing(Witch witch, HumanoidMind mind) {
        return spaced(mind.directive()) && mind.opponent()
                .filter(opponent -> opponent.isAlive() && !HumanoidWitchFacts.ally(witch, opponent))
                .flatMap(opponent -> spacing(witch, opponent)).isPresent();
    }

    /** 眼下走的就是上面那条距离带。 */
    static boolean spaced(HumanoidMotion.Directive directive) {
        return directive.equals(spacing());
    }

    private static HumanoidMotion.Directive spacing() {
        // 比投掷最近距离多退两格、比最远距离少一格，免得停在边上来回够不着。
        double maximum = Math.max(0, throwRange().maximum() - RETURN_MARGIN);
        return HumanoidMotion.Directive.holdRange(Math.min(throwRange().minimum() + CLOSE_MARGIN, maximum), maximum);
    }

    private double range() {
        double maximum = weapon(mob) == Weapon.THROWN
                ? throwRange().maximum() : MAXIMUM_RANGE;
        return Math.min(mob.getAttributeValue(Attributes.FOLLOW_RANGE), maximum);
    }

    /** 退过了头、够不着对手时，走回够得着的边上再站住；够得着就为空，照旧按大脑的指令退。 */
    Optional<HumanoidMotion.Directive> returning(LivingEntity opponent, double safeDistance) {
        if (!armed(mob) || mob.distanceTo(opponent) <= range()) {
            return Optional.empty();
        }
        double edge = Math.max(0, range() - RETURN_MARGIN);
        return Optional.of(HumanoidMotion.Directive.holdRange(Math.min(safeDistance, edge), edge));
    }

    private boolean clear(LivingEntity opponent) {
        // 活着、看得见、够得着，自己没被定住，也没在放功法或跃在空中。
        return opponent.isAlive() && mob.distanceTo(opponent) <= range()
                && !HumanoidBrain.blocksRanged(mob) && !HumanoidTechniqueHost.isCasting(mob)
                && ((TechniqueLeapAccess) mob).meridian$getLeap() == null
                && mob.getSensing().hasLineOfSight(opponent);
    }

    private boolean bow(LivingEntity opponent) {
        // 拉弓不耽误走路；拉到快满时站住转身，满了就放。手废了拉不开弓，这里就一直只退不射。
        if (!mob.isUsingItem()) {
            drawing = false;
            if (mob.tickCount >= readyAt) {
                mob.startUsingItem(ProjectileUtil.getWeaponHoldingHand(mob, Items.BOW));
                drawing = mob.isUsingItem();
            }
            return false;
        }
        int held = mob.getTicksUsingItem();
        if (held < DRAW_TICKS) {
            return held >= DRAW_TICKS - TURN_TICKS;
        }
        drawing = false;
        mob.stopUsingItem();
        ((RangedAttackMob) mob).performRangedAttack(opponent, BowItem.getPowerForTime(held));
        released();
        int interval = mob.level().getDifficulty() == Difficulty.HARD ? HARD_BOW_INTERVAL : BOW_INTERVAL;
        readyAt = mob.tickCount + HumanoidTempo.attackInterval(mob, interval);
        return true;
    }

    private boolean crossbow(LivingEntity opponent) {
        // 先上弦，上好后等一会儿再放，等的最后几 tick 站住转身。
        var hand = ProjectileUtil.getWeaponHoldingHand(mob, Items.CROSSBOW);
        ItemStack stack = mob.getItemInHand(hand);
        var shooter = (CrossbowAttackMob) mob;
        if (CrossbowItem.isCharged(stack)) {
            if (readyAt == UNSET) {
                int aim = CROSSBOW_AIM_TICKS + mob.getRandom().nextInt(CROSSBOW_AIM_TICKS);
                readyAt = mob.tickCount + HumanoidTempo.attackInterval(mob, aim);
            }
            if (mob.tickCount < readyAt) {
                return mob.tickCount >= readyAt - TURN_TICKS;
            }
            readyAt = UNSET;
            shooter.performRangedAttack(opponent, 1 /* power */);
            released();
            return true;
        }
        readyAt = UNSET;
        if (!mob.isUsingItem()) {
            mob.startUsingItem(hand);
            drawing = mob.isUsingItem();
            shooter.setChargingCrossbow(drawing);
            return false;
        }
        if (mob.getTicksUsingItem() >= CrossbowItem.getChargeDuration(stack, mob)) {
            drawing = false;
            mob.releaseUsingItem();
            shooter.setChargingCrossbow(false /* charging */);
        }
        return false;
    }

    private boolean thrown(LivingEntity opponent) {
        // 投药没有拉弓过程，只按间隔出手；出手前几 tick 站住转身。正在喝药时原版入口自己不投，喝完再算。
        if (((Witch) mob).isDrinkingPotion()) {
            return false;
        }
        if (readyAt == UNSET) {
            readyAt = mob.tickCount + HumanoidTempo.attackInterval(mob, THROW_WINDUP);
        }
        if (crowded(opponent)) {
            return false;
        }
        if (mob.tickCount < readyAt) {
            return mob.tickCount >= readyAt - TURN_TICKS;
        }
        ((RangedAttackMob) mob).performRangedAttack(opponent, 1 /* power */);
        released();
        readyAt = mob.tickCount + HumanoidTempo.attackInterval(mob, THROW_INTERVAL);
        return true;
    }

    private boolean crowded(LivingEntity opponent) {
        // 对手贴在投掷最近距离以内：先走开，拖太久还没走开就算了。
        if (mob.distanceTo(opponent) >= throwRange().minimum()) {
            closeTicks = 0;
            return false;
        }
        closeTicks = mob.tickCount == closeAt + 1 ? closeTicks + 1 : 1;
        closeAt = mob.tickCount;
        return closeTicks <= CLOSE_PATIENCE;
    }
}
