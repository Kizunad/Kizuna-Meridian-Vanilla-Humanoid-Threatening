package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.Anatomy;
import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.humanoid.server.Encounter.Incoming;
import dev.kizuna.meridian.humanoid.server.Encounter.Opening;
import dev.kizuna.meridian.humanoid.server.StrikeGeometry;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages.HealthTarget;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageKind;
import dev.kizuna.meridian.technique.fabric.world.TechniqueStrikeSides;
import dev.kizuna.meridian.technique.fabric.world.TechniqueWorldEffects;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.ActiveCast;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Hand;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.HeldItemRules;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.InjuryKind;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.StrikeShape;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.WeaponStrike;
import dev.kizuna.meridian.technique.server.TechniqueForecasts;
import dev.kizuna.meridian.vanilla.MuscleRules;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Optional;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;

/** 按 Damage 同一规则估算打击：护甲前剂量乘肌力系数换成身体 HP，再求僵直；以及来袭打击是否覆盖我、往哪走出。 */
final class HumanoidStrikeEstimates {
    private static final double SINGLE_TARGET_HALF_ANGLE_DEGREES = 30;
    private static final double HALF = 0.5;

    /** 一次打击的身体 HP 剂量与致伤种类。 */
    record Dose(double hp, InjuryKind injury) { }

    /** 走出来袭范围的距离与落脚点。 */
    record Exit(double distance, Vec3 point) { }

    private HumanoidStrikeEstimates() {
        // 纯估算，不提交做功或伤害。
    }

    static Optional<Dose> dose(LivingEntity actor, BodySnapshot actorBody, Hand hand, HeldItemRules rules,
                               WeaponStrike strike, LivingEntity target) {
        // 空手或装物容器估不出剂量；肌力系数读出手者现有快照。
        var estimate = TechniqueWorldEffects.estimate(actor, hand, rules, strike, target);
        if (estimate.isEmpty()) {
            return Optional.empty();
        }
        var grip = grip(hand, estimate.get());
        double coefficient = VanillaDamageFabric.estimateStrikeCoefficient(BodyProtobuf.toMessage(actorBody),
                actor, grip);
        double hp = VanillaDamageFabric.preferences().damageHp(estimate.get().dose() * coefficient);
        return Optional.of(new Dose(hp, estimate.get().injury()));
    }

    private static MuscleRules.Grip grip(Hand hand, TechniqueWorldEffects.DoseEstimate estimate) {
        // 双手握持优先，其次按选定手。
        if (estimate.twoHanded()) {
            return MuscleRules.Grip.TWO_HANDED;
        }
        if (hand == Hand.OFF_HAND) {
            return MuscleRules.Grip.OFF_HAND;
        }
        return MuscleRules.Grip.MAIN_HAND;
    }

    static long staggerMillis(Dose dose, BodySnapshot target) {
        // 以目标最大的部位为命中点，是偏保守的估计；伤害种类与致伤种类同名。
        Anatomy.PartDefinition largest = target.structure().parts().stream()
                .max(Comparator.comparingDouble(Anatomy.PartDefinition::maxHp))
                .orElseThrow();
        var hit = HealthTarget.newBuilder()
                .setPartId(largest.id().value())
                .build();
        var kind = DamageKind.valueOf(dose.injury().name());
        return VanillaDamageFabric.preferences().stagger().millis(BodyProtobuf.toMessage(target), hit, kind,
                dose.hp());
    }

    static Optional<Incoming> incoming(LivingEntity self, BodySnapshot selfBody, HumanoidOpponent opponent) {
        // 对方最早一击；没有打击的起手也给出来袭，供打断判断，只是不覆盖我。
        var cast = opponent.cast();
        if (cast.isEmpty()) {
            return Optional.empty();
        }
        var forecast = cast.get();
        var traits = EnumSet.noneOf(Incoming.Trait.class);
        if (forecast.interruptible()) {
            traits.add(Incoming.Trait.INTERRUPTIBLE);
        }
        var next = next(forecast);
        if (next.isEmpty()) {
            return Optional.of(new Incoming(Long.MAX_VALUE, forecast.millisUntilWarmupEnd(), 0, traits,
                    opening(forecast)));
        }
        var window = next.get();
        if (covers(self, opponent.entity(), forecast.active(), window.strike())) {
            traits.add(Incoming.Trait.COVERS);
        }
        double ratio = doseRatio(self, selfBody, opponent, forecast.active(), window.strike());
        return Optional.of(new Incoming(window.millisUntilHit(), forecast.millisUntilWarmupEnd(), ratio, traits,
                opening(forecast)));
    }

    private static Opening opening(TechniqueForecasts.CastForecast forecast) {
        // 功法库的窗口换成战术层自己的空当。
        var opening = forecast.opening();
        return switch (opening.window()) {
            case WINDUP -> new Opening(Opening.Window.WINDUP, opening.remainingMillis());
            case RECOVERY -> new Opening(Opening.Window.RECOVERY, opening.remainingMillis());
            case NONE -> Opening.NONE;
        };
    }

    private static Optional<TechniqueForecasts.StrikeWindow> next(TechniqueForecasts.CastForecast forecast) {
        // 未来最先命中的一击。
        return forecast.strikes().stream()
                .min(Comparator.comparingLong(TechniqueForecasts.StrikeWindow::millisUntilHit));
    }

    private static double doseRatio(LivingEntity self, BodySnapshot selfBody, HumanoidOpponent opponent,
                                    ActiveCast active, WeaponStrike strike) {
        // 预计剂量占我最弱存活部位当前 HP；估不出剂量时为 0。
        double weakest = HumanoidFighters.weakestPartHp(selfBody);
        var observation = opponent.observation().orElseThrow();
        var dose = dose(opponent.entity(), observation.body(), active.getSelectedHand(), active.getHeldItemRules(),
                strike, self);
        if (dose.isEmpty()) {
            return 0;
        }
        if (weakest <= 0) {
            return Double.POSITIVE_INFINITY;
        }
        return dose.get().hp() / weakest;
    }

    static boolean covers(LivingEntity self, LivingEntity caster, ActiveCast active, WeaponStrike strike) {
        // 单体打击只覆盖它瞄准的人（没写目标时覆盖锥内任何人）；扇形按水平几何。
        String targetId = active.getRequest().getTargetId();
        if (strike.getShape() == StrikeShape.SINGLE_TARGET && !targetId.isEmpty()
                && !targetId.equals(self.getStringUUID())) {
            return false;
        }
        return StrikeGeometry.covers(sector(caster, strike, active.getSelectedHand()), point(self.position()));
    }

    static Optional<Exit> exit(Mob self, HumanoidOpponent opponent) {
        // 最早一击覆盖我时，只有寻路确认可达的出口才算能走出范围。
        var cast = opponent.cast();
        var next = cast.flatMap(HumanoidStrikeEstimates::next);
        if (next.isEmpty()) {
            return Optional.empty();
        }
        WeaponStrike strike = next.get().strike();
        if (!covers(self, opponent.entity(), cast.get().active(), strike)) {
            return Optional.empty();
        }
        var sector = sector(opponent.entity(), strike, cast.get().active().getSelectedHand());
        double distance = StrikeGeometry.exitDistance(sector, point(self.position()));
        Vec3 away = HumanoidMotion.away(self, opponent.entity());
        Vec3 destination = self.position().add(away.scale(distance));
        var path = self.getNavigation().createPath(destination.x, destination.y, destination.z, 0);
        if (path == null || !path.canReach()) {
            return Optional.empty();
        }
        double walkingDistance = 0;
        Vec3 previous = self.position();
        for (int index = 0; index < path.getNodeCount(); index++) {
            Vec3 waypoint = path.getEntityPosAtNode(self, index);
            walkingDistance += previous.distanceTo(waypoint);
            previous = waypoint;
        }
        return Optional.of(new Exit(Math.max(distance, walkingDistance), destination));
    }

    private static StrikeGeometry.Sector sector(LivingEntity caster, WeaponStrike strike, Hand hand) {
        InteractionHand held = hand == Hand.OFF_HAND ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
        // 和功法库的打击同一处换算：距离加起手选定那只手上兵器的长度，打身侧的式偏向动作挥过去的那一侧。
        WeaponStrike resolved = TechniqueStrikeSides.resolve(strike, caster, held);
        double facing = caster.getYRot() + resolved.getFacingOffset().getValue();
        return new StrikeGeometry.Sector(point(caster.position()), facing, resolved.getDistance().getValue(),
                halfAngle(strike));
    }

    private static double halfAngle(WeaponStrike strike) {
        // 单体打击按 60° 锥计；扇形取目录张角的一半。
        if (strike.getShape() == StrikeShape.SECTOR) {
            return strike.getAngle().getValue() * HALF;
        }
        return SINGLE_TARGET_HALF_ANGLE_DEGREES;
    }

    private static StrikeGeometry.Point point(Vec3 position) {
        // 水平面坐标。
        return new StrikeGeometry.Point(position.x, position.z);
    }
}
