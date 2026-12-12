package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.Decision;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.DebugQi;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.DebugQiMode;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.FailureCode;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.world.TechniquePlacementScope;
import dev.kizuna.meridian.technique.fabric.world.TechniquePlacementScope.Lean;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastOutcome;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastRequest;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.HorizontalDirection;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Placement;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueReference;
import dev.kizuna.meridian.technique.server.TechniqueState;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.phys.Vec3;

/**
 * 生人按时机选式、按落点摆视线：对手一直重复同一式，开着 AI 的一方见起手用截击、见收势用加重；
 * 出分高低落点的式时，眼睛看到哪儿就落到哪一组。式见 timing_catalog.txtpb，权重都是 0，平常选式抽不到。
 */
public final class HumanoidTimingGameTest {
    private static final int TIMEOUT = 500;
    private static final int DUEL_TICKS = 400;
    private static final String NAMESPACE = "meridian_humanoid_test:";
    private static final BlockPos FIGHTER_POS = new BlockPos(2, 0, 2);
    private static final BlockPos OPPONENT_POS = new BlockPos(2, 0, 4);
    /** 一格外：等高的人看对方眼睛，比看躯干的线高出二十多度，过了抬头门槛；也在拳掌起手距离以内。 */
    private static final BlockPos NEAR_POS = new BlockPos(2, 0, 3);
    private static final int TRACE_LIMIT = 16;
    /** 生人的活动圈半径（格）：对手在一到两格外，圈内任何一点都还在截击拳三米以内。 */
    private static final int HOME_RADIUS = 1;
    private static final double OPPONENT_HEALTH = 1000;
    private static final int CAST_ID_LIMIT = 1000;
    private static final HumanoidMotion.Speeds SPEEDS = new HumanoidMotion.Speeds(1, 1);

    @GameTest(maxTicks = TIMEOUT, environment = NAMESPACE + "brain_intercept")
    public void brainInterceptsAnUninterruptibleWindup(GameTestHelper context) {
        // 对手的起手受击打不断，只有截击的式断得了：大脑出截击，对手那一式在打出来以前就没了。
        duel(context, new Scene("slow_windup", "intercept_jab", Decision.Action.INTERRUPT, NEAR_POS));
    }

    @GameTest(maxTicks = TIMEOUT, environment = NAMESPACE + "brain_punish")
    public void brainPunishesALongRecovery(GameTestHelper context) {
        // 对手一拳打完要收两秒半：大脑指名出加重的式，打中时给硬直。
        duel(context, new Scene("long_recovery", "punish_jab", Decision.Action.STRIKE, OPPONENT_POS));
    }

    @GameTest
    public void gazeDecidesWhereThePlacedFormLands(GameTestHelper context) {
        // 一格外等高的对手：看眼睛会被当成抬头；按这一式摆视线以后，平视、低头、抬头各落到自己那一组。
        Vindicator opponent = spawn(context, NEAR_POS);
        try {
            Placement placement = HumanoidGaze.placement(TechniqueFabric.service().registry()
                    .findLatest(NAMESPACE + "placed_jab").orElseThrow()).orElseThrow();
            for (Lean lean : Lean.values()) {
                checkLean(context, opponent, placement, lean);
            }
        } finally {
            leave(opponent);
        }
        context.succeed();
    }

    private static void checkLean(GameTestHelper context, Vindicator opponent, Placement placement, Lean lean) {
        // 每一档换一个新出手的人：同一人连出三拳会撞上冷却，收会话后学过的卷也不一定还在。
        Vindicator fighter = spawn(context, FIGHTER_POS);
        try {
            learn(fighter, "placed_jab");
            look(fighter, opponent);
            String idle = group(fighter, opponent, placement);
            context.assertTrue(idle.equals("head"), "没在施放时看对方眼睛应算抬头，实际 " + idle + "，俯仰 "
                    + fighter.getXRot() + "，比躯干线低 " + TechniquePlacementScope.pitchBelowLine(fighter, opponent));
            CastOutcome outcome = cast(fighter, opponent, "placed_jab", castIdFor(placement, lean));
            context.assertTrue(HumanoidTechniqueHost.hasActiveCast(fighter), lean + " 那一拳没起手：" + outcome.getPhase()
                    + " " + outcome.getFailure() + " " + outcome.getFrameworkFailure() + " " + outcome.getReason());
            look(fighter, opponent);
            String expected = switch (lean) {
                case LEVEL -> "torso";
                case LOW -> "legs";
                case HIGH -> "head";
            };
            String landed = group(fighter, opponent, placement);
            context.assertTrue(landed.equals(expected), lean + " 落到 " + landed + "，俯仰 " + fighter.getXRot());
        } finally {
            leave(fighter);
        }
    }

    /** 一局：对手反复出哪一式、站在哪，生人该用哪一式接，决策动作是哪个。 */
    private record Scene(String opponentForm, String answer, Decision.Action action, BlockPos opponentPos) { }

    /** 一局里看到过的决策，按 tick 去重；大脑自己只留最近二十条，排查要看开头。 */
    private static final class Trace {
        private final Map<Long, Decision> seen = new TreeMap<>();
        private final Map<String, Integer> opponentRefusals = new TreeMap<>();
        private final Map<String, Integer> fighterCasting = new TreeMap<>();
        private final Map<String, Integer> stances = new TreeMap<>();
        private int opponentCasts;
        private int fighterCastTicks;
        private String start = "";

        void refused(CastOutcome outcome) {
            // 对手起手没成时按原因计数：随机出生的身体做不了功，对手就一直起不来。
            opponentRefusals.merge(outcome.getPhase() + "/" + outcome.getFailure() + "/"
                    + outcome.getFrameworkFailure(), 1, Integer::sum);
        }

        String tally() {
            // 整局的决策按「动作/式」计数，开头那十几条看不到后面出没出过手。
            var counts = new TreeMap<String, Integer>();
            seen.values().forEach(decision -> counts.merge(decision.action() + "/"
                    + decision.technique().orElse("-"), 1, Integer::sum));
            return counts + " 姿态 " + stances + " 生人在放 " + fighterCasting + " 对手起手被拒 " + opponentRefusals;
        }

        void record(Mob fighter) {
            // 收下这一 tick 能看到的决策，记生人在施放的 tick 数。
            HumanoidBrain.decisions(fighter.getUUID()).forEach(logged -> seen.putIfAbsent(logged.tick(),
                    logged.decision()));
            if (HumanoidTechniqueHost.hasActiveCast(fighter)) {
                fighterCastTicks++;
                String form = HumanoidTechniqueHost.activeDefinition(fighter).map(definition -> definition.getId())
                        .orElse("?");
                fighterCasting.merge(form, 1, Integer::sum);
            }
            HumanoidBrain.stance(fighter.getUUID())
                    .ifPresent(stance -> stances.merge(stance.name(), 1, Integer::sum));
        }

        String summary() {
            // 开头若干条决策和计数。
            var head = seen.entrySet().stream().limit(TRACE_LIMIT)
                    .map(entry -> entry.getKey() + ":" + entry.getValue().action() + "/"
                            + entry.getValue().technique().orElse("-") + "/" + entry.getValue().reason())
                    .toList();
            return "对手起式 " + opponentCasts + " 次，生人施放中 " + fighterCastTicks + " tick，开局 " + start
                    + "，整局计数 " + tally() + "，开头决策 " + head;
        }
    }

    private static void duel(GameTestHelper context, Scene scene) {
        // 对手不动、血厚，一收完就再起；生人开着 AI，只会接招的那一式。
        Vindicator fighter = spawn(context, FIGHTER_POS);
        Vindicator opponent = spawn(context, scene.opponentPos());
        opponent.getAttribute(Attributes.MAX_HEALTH).setBaseValue(OPPONENT_HEALTH);
        opponent.setHealth((float) OPPONENT_HEALTH);
        learn(opponent, scene.opponentForm());
        learn(fighter, scene.answer());
        fill(context, opponent);
        fill(context, fighter);
        HumanoidDuties.standGround(fighter, true);
        // 圈住生人：整仓跑时随机出生偶尔评成撤退，走出拳距就再没机会接招；圈内退不了就站住守。
        fighter.setHomeTo(context.absolutePos(FIGHTER_POS), HOME_RADIUS);
        opponent.setTarget(fighter);
        fighter.setTarget(opponent);
        var trace = new Trace();
        trace.start = describe(fighter, opponent);
        fighter.setNoAi(false /* aiDisabled */);
        watch(context, scene, trace, fighter, opponent, DUEL_TICKS);
    }

    private static void fill(GameTestHelper context, Mob mob) {
        // 随机出生的真元有多有少，补满再开打，免得起不了手。
        DebugQi fill = DebugQi.newBuilder().setMode(DebugQiMode.FILL_LUMENS).build();
        FailureCode result = HumanoidHealthHost.debugQi(mob, fill);
        context.assertTrue(result == FailureCode.FAILURE_CODE_UNSPECIFIED, "补真元被拒：" + result);
    }

    private static String describe(Mob fighter, Mob opponent) {
        // 生人此刻的身体状况、会的式、两手拿的东西和与对手的距离，失败时对照用。
        var body = BodyProtobuf.fromMessage(((HumanoidEntityAccess) fighter).meridian$humanoidBody().snapshot());
        var known = TechniqueState.read(HumanoidTechniqueHost.prepare(fighter).body().currentBody())
                .getKnownList().stream().map(entry -> entry.getTechnique().getId()).toList();
        return "condition=" + HumanoidFighters.condition(body) + " 会 " + known + " 手 "
                + fighter.getMainHandItem() + "/" + fighter.getOffhandItem() + " 距离=" + fighter.distanceTo(opponent);
    }

    private static void watch(GameTestHelper context, Scene scene, Trace trace, Mob fighter, Mob opponent,
                              int ticksLeft) {
        // 每 tick 看一次：指名出了接招的式，对手随后进了硬直，就算接上。
        trace.record(fighter);
        boolean answered = HumanoidBrain.decisions(fighter.getUUID()).stream()
                .map(HumanoidMind.Logged::decision)
                .anyMatch(decision -> decision.action() == scene.action()
                        && decision.technique().equals(Optional.of(NAMESPACE + scene.answer())));
        boolean staggered = TechniqueFabric.service().staggerRemainingMillis(opponent.getUUID()) > 0;
        boolean broken = scene.action() != Decision.Action.INTERRUPT
                || !HumanoidTechniqueHost.hasActiveCast(opponent);
        if (answered && staggered && broken) {
            leave(fighter);
            leave(opponent);
            context.succeed();
            return;
        }
        if (ticksLeft == 0) {
            String log = trace.summary() + " 收局 " + describe(fighter, opponent) + " 最近施放失败："
                    + HumanoidBrain.lastFailure(fighter.getUUID());
            leave(fighter);
            leave(opponent);
            context.fail("生人没有按时机接上：选过=" + answered + " " + log);
            return;
        }
        if (!staggered && !HumanoidTechniqueHost.hasActiveCast(opponent)) {
            CastOutcome outcome = cast(opponent, fighter, scene.opponentForm(), UUID.randomUUID().toString());
            if (HumanoidTechniqueHost.hasActiveCast(opponent)) {
                trace.opponentCasts++;
            } else {
                trace.refused(outcome);
            }
        }
        context.runAfterDelay(1, () -> watch(context, scene, trace, fighter, opponent, ticksLeft - 1));
    }

    private static Vindicator spawn(GameTestHelper context, BlockPos relative) {
        // 真炁卫道士，先不开 AI；学卷表在用例的环境里清空，只会测试给的式。
        Vindicator mob = EntityTypes.VINDICATOR.create(context.getLevel(), EntitySpawnReason.COMMAND);
        Vec3 position = Vec3.atBottomCenterOf(context.absolutePos(relative));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        mob.setPersistenceRequired();
        mob.setNoAi(true /* aiDisabled */);
        mob.setOnGround(true /* onGround */);
        HumanoidSpeciesBirths.birth(mob, HumanoidTier.TRUE_QI);
        context.assertTrue(context.getLevel().addFreshEntity(mob), "卫道士未加入世界");
        return mob;
    }

    private static void learn(Mob mob, String form) {
        // 测试卷一卷一式。
        HumanoidTechniqueHost.prepare(mob);
        TechniqueFabric.service().learn(mob.getUUID(), NAMESPACE + form + "_volume");
    }

    private static CastOutcome cast(Mob mob, LivingEntity target, String form, String castId) {
        // 直接请求施放，不经过大脑；冷却中会被拒绝，下一 tick 再来。交回结果，没起手时看原因。
        var body = HumanoidTechniqueHost.prepare(mob).body().currentBody();
        var reference = TechniqueFabric.service().registry().findLatest(NAMESPACE + form).orElseThrow();
        return TechniqueFabric.service().cast(mob.getUUID(), CastRequest.newBuilder()
                .setBodyId(body.id().value())
                .setTechnique(TechniqueReference
                        .newBuilder().setId(reference.getId()).setVersion(reference.getVersion()))
                .setCastId(castId)
                .setDirection(HorizontalDirection.newBuilder().setZ(1))
                .setTargetId(target.getStringUUID())
                .build());
    }

    private static String castIdFor(Placement placement, Lean lean) {
        // 看哪一档只由施放号决定：找一个正好抽到这一档的号。
        var rules = HumanoidBrain.config().response().gaze();
        for (int index = 0; index < CAST_ID_LIMIT; index++) {
            String candidate = new UUID(0, index).toString();
            if (HumanoidGaze.lean(placement, candidate, rules) == lean) {
                return candidate;
            }
        }
        throw new IllegalStateException("没有抽到 " + lean + " 的施放号");
    }

    private static void look(Mob mob, LivingEntity target) {
        // 和大脑每 tick 走的同一条路：下移动指令，再让原版视线控制转过去。
        var mind = new HumanoidMind();
        mind.engage(target);
        HumanoidMotion.apply(mob, mind, HumanoidMotion.Directive.STAYING, SPEEDS);
        mob.getLookControl().tick();
    }

    private static String group(Mob mob, LivingEntity target, Placement placement) {
        // 此刻打出去会落到哪一组。
        return TechniquePlacementScope.group(mob, target, placement);
    }

    private static void leave(Mob mob) {
        // 收掉身体会话再移除。
        HumanoidTechniqueHost.removed(mob);
        mob.discard();
    }
}
