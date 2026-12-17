package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.world.TechniqueExploitScope;
import dev.kizuna.meridian.technique.fabric.world.TechniquePlacementScope;
import dev.kizuna.meridian.technique.fabric.world.TechniqueSettleFeel;
import dev.kizuna.meridian.technique.fabric.world.TechniqueShoveScope;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastPhase;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastRequest;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.EffectIntent;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.LegStrike;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.LegStrikeIntent;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.LimbStrike;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.LimbStrikeIntent;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueEffect;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueReference;
import dev.kizuna.meridian.technique.server.TechniqueHost;
import dev.kizuna.meridian.technique.server.TechniqueService.StaggerKind;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import net.minecraft.world.phys.Vec3;

import static dev.kizuna.meridian.humanoid.fabric.HumanoidGameTestTicks.DEFAULT_TIMEOUT;

/**
 * 第③批（TWIST-WIRING）：千里腿写了却没生效的式效果逐式各一条，外加腿击换肢击前后剂量不变的对照。
 * 出腿的是流浪商人（类人正式效果宿主），目录里那一下原样交给它的肢击执行器；对手按需是牛或另一个商人。
 * 千里腿目录由 handoff/twist-wiring/apply_batch3.py 改；主线目录上跑，逐式那几条全红。
 */
public final class HumanoidPeddlerTwistGameTest {
    private static final String PREFIX = "meridian_peddler:";
    private static final String BOOK = PREFIX + "legwork";
    private static final int TIMEOUT = 140;
    private static final int ACTOR_X = 2;
    private static final int ACTOR_Z = 2;
    private static final int GROUND = 2;
    private static final float FACING_SOUTH = 0;
    private static final float FACING_NORTH = 180;
    /** 对手站在身前（或身后）这么远：每一脚都够得着。 */
    private static final double APART = 1.5;
    private static final float TOUGH = 1000;
    /** 对手出蹬脚：起手 1950 毫秒；隔 10 刻（500 毫秒）踢它还在起手里。 */
    private static final String OPPONENT_FORM = "push_kick";
    private static final int IN_WINDUP = 10;
    private static final int SLIDE_TICKS = 30;
    private static final double MOVED = 0.2;
    private static final double NOT_LIFTED = 0.2;
    /** 站不稳：远低于站位设置里「站不稳」的门槛。 */
    private static final double LAME_LEGS = 0.3;
    /** 两组之间隔这么远，互相踢不着。 */
    private static final double LANE = 4;
    /** 接续加重：这边掉血比对照多出倍率的一半以上（目录写 1.5 倍）。 */
    private static final double DOSE = 1.5;
    private static final double SAME_DOSE = 0.001;
    private static final double NEAR = 1;
    private static final Map<UUID, String> LANDINGS = new ConcurrentHashMap<>();
    private static final Set<UUID> LAME = ConcurrentHashMap.newKeySet();
    private static boolean listening;

    @GameTest(maxTicks = TIMEOUT)
    public void snapKickInterceptsAWindUp(GameTestHelper test) {
        // 截击：身前的人正在起手，弹腿踢中，它那一式当场断掉、响截击声。
        intercept(test, "snap_kick", APART, FACING_SOUTH);
    }

    @GameTest(maxTicks = TIMEOUT)
    public void muleKickInterceptsAWindUpBehind(GameTestHelper test) {
        // 截击：身后的人正在起手，蹶子踢中，它那一式当场断掉、响截击声。
        intercept(test, "mule_kick", -APART, FACING_NORTH);
    }

    @GameTest(maxTicks = TIMEOUT)
    public void pushKickShovesTheTargetBack(GameTestHelper test) {
        // 逼退：蹬中以后人贴地滑开，不被原版击退抛起来。
        shove(test, "push_kick", "push_kick");
    }

    @GameTest(maxTicks = TIMEOUT)
    public void whirlwindShovesAnUnhurtTarget(GameTestHelper test) {
        // 逼退：腿没伤的人只被扫开。
        shove(test, "whirlwind", "whirlwind");
    }

    @GameTest(maxTicks = TIMEOUT)
    public void groundSweepTakesDownAnUnsteadyTarget(GameTestHelper test) {
        // 绊倒：站不稳的人被扫倒在地。
        listen();
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        WanderingTrader target = opponent(test, actor, APART, FACING_NORTH);
        LAME.add(target.getUUID());
        try {
            kick(actor, target, "ground_sweep", "ground_sweep");
            test.assertTrue(downed(target), "绊倒：站不稳的人被扫中没倒地");
            test.succeed();
        } finally {
            LAME.remove(target.getUUID());
        }
    }

    @GameTest(maxTicks = TIMEOUT)
    public void roundhouseLandsOnTheTorso(GameTestHelper test) {
        // 落点：平视鞭腿，落在躯干。
        lands(test, "roundhouse", "roundhouse", "torso");
    }

    @GameTest(maxTicks = TIMEOUT)
    public void axeKickLandsOnTheArms(GameTestHelper test) {
        // 落点：平视下劈，落在肩臂。
        lands(test, "axe_kick", "axe_kick", "arms");
    }

    @GameTest(maxTicks = TIMEOUT)
    public void tripleKickPilesOntoAHurtLeg(GameTestHelper test) {
        // 接续：对方腿已伤，三连踢落在伤腿上、更重；对照那边腿完好，接续不成立。
        listen();
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        WanderingTrader other = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        place(test, other, LANE, 0, FACING_SOUTH);
        Cow hurt = cow(test, 0, APART);
        Cow sound = cow(test, LANE, APART);
        LAME.add(hurt.getUUID());
        var held = ConcurrentHashMap.<UUID>newKeySet();
        try (var ignored = TechniqueExploitScope.listen((entity, exploit) -> held.add(entity.getUUID()))) {
            float[] before = {hurt.getHealth(), sound.getHealth()};
            kick(actor, hurt, "triple_kick", "triple_kick_2");
            kick(other, sound, "triple_kick", "triple_kick_2");
            float exploited = before[0] - hurt.getHealth();
            float plain = before[1] - sound.getHealth();
            test.assertTrue(plain > 0, "对照那一脚没踢中，比不出接续");
            test.assertTrue(held.contains(hurt.getUUID()), "接续：对方腿已伤，三连踢的接续没成立");
            test.assertTrue(!held.contains(sound.getUUID()), "接续：腿完好也成立了");
            test.assertTrue("legs".equals(LANDINGS.get(hurt.getUUID())),
                    "接续落点：落在 " + LANDINGS.get(hurt.getUUID()) + "，接续写的是 legs");
            test.assertTrue(exploited > plain * (1 + (DOSE - 1) / 2), "接续加重：这边掉 " + exploited + "，对照 " + plain);
            test.succeed();
        } finally {
            LAME.remove(hurt.getUUID());
        }
    }

    @GameTest(maxTicks = TIMEOUT)
    public void whirlwindTakesDownAHurtLeg(GameTestHelper test) {
        // 接续：对方腿已伤，旋风腿必倒。
        listen();
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        WanderingTrader target = opponent(test, actor, APART, FACING_NORTH);
        LAME.add(target.getUUID());
        var held = ConcurrentHashMap.<UUID>newKeySet();
        try (var ignored = TechniqueExploitScope.listen((entity, exploit) -> held.add(entity.getUUID()))) {
            kick(actor, target, "whirlwind", "whirlwind");
            test.assertTrue(held.contains(target.getUUID()), "接续：对方腿已伤，旋风腿的接续没成立");
            test.assertTrue(downed(target), "接续绊倒：对方没倒地");
            test.succeed();
        } finally {
            LAME.remove(target.getUUID());
        }
    }

    @GameTest(maxTicks = TIMEOUT)
    public void everyKickDosesTheSameAsALegStrikeAndALimbStrike(GameTestHelper test) {
        // 腿击换肢击的对照：每一脚按肢击踢一头牛、按同号字段还原的腿击踢另一头，掉的血一样。
        // 两边都去掉本批新写的结算字段，只比换类型这一件事。
        WanderingTrader limbActor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        WanderingTrader legActor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        place(test, legActor, LANE, 0, FACING_SOUTH);
        var registry = TechniqueFabric.service().registry();
        var legRules = registry.books().stream().filter(book -> book.getId().equals(BOOK))
                .findFirst().orElseThrow().getLegRules();
        int compared = 0;
        for (var definition : registry.definitions()) {
            if (!definition.getId().startsWith(PREFIX)) {
                continue;
            }
            for (TechniqueEffect effect : definition.getEffectsList()) {
                if (!effect.hasLimbStrike()) {
                    continue;
                }
                LimbStrike limb = bare(effect.getLimbStrike());
                boolean behind = limb.getFacing().name().equals("STRIKE_BACKWARD");
                double south = behind ? -APART : APART;
                Cow limbCow = cow(test, 0, south);
                Cow legCow = cow(test, LANE, south);
                float[] before = {limbCow.getHealth(), legCow.getHealth()};
                submit(limbActor, limbCow, EffectIntent.newBuilder()
                        .setLimbStrike(LimbStrikeIntent.newBuilder().setStrike(limb).setLegRules(legRules)));
                submit(legActor, legCow, EffectIntent.newBuilder()
                        .setLegStrike(LegStrikeIntent.newBuilder().setStrike(leg(limb)).setLegRules(legRules)));
                float limbLoss = before[0] - limbCow.getHealth();
                float legLoss = before[1] - legCow.getHealth();
                String label = definition.getId() + " " + limb.getDedupGroup();
                test.assertTrue(limbLoss > 0, "肢击没踢中 " + label);
                test.assertTrue(Math.abs(limbLoss - legLoss) < SAME_DOSE,
                        "换类型改了剂量 " + label + "：肢击 " + limbLoss + "，腿击 " + legLoss);
                limbCow.discard();
                legCow.discard();
                compared++;
            }
        }
        test.assertTrue(compared > 0, "千里腿目录里一脚肢击也没有（还没换）");
        test.succeed();
    }

    private static void intercept(GameTestHelper test, String form, double south, float opponentYaw) {
        // 对手（另一个商人，把我当敌人）背对着我起蹬脚；它还在起手时我出这一脚。
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        WanderingTrader opponent = opponent(test, actor, south, opponentYaw);
        cast(test, opponent, OPPONENT_FORM);
        test.runAfterDelay(IN_WINDUP, () -> {
            test.assertTrue("WINDUP".equals(window(opponent)), "对手此刻不在起手里：" + window(opponent));
            var heard = heard(opponent, () -> kick(actor, opponent, form, form));
            test.assertTrue(heard.contains("intercept"), "截击：起手里踢中，没响截击声 " + heard + " " + form);
            test.assertTrue(window(opponent).isEmpty(), "截击：对手那一式没断 " + window(opponent) + " " + form);
            test.succeed();
        });
    }

    private static void shove(GameTestHelper test, String form, String group) {
        // 牛在石地上，有物理、没有自主行动；踢一下，等它滑停，量和出腿的人的水平距离。
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        Cow target = cow(test, 0, APART);
        target.setNoAi(false /* noAi */);
        target.setNoGravity(false /* noGravity */);
        // 刚摆好的这一刻还没落地判定；靶子就站在石地上，按站稳算：站位不按腾空折算，原版击退在地上才往上抛，
        // 主线（原版击退）上「没被抛起来」这一条才红得出来。
        target.setOnGround(true /* onGround */);
        Vec3 start = target.position();
        double[] highest = {start.y};
        float before = target.getHealth();
        kick(actor, target, form, group);
        test.assertTrue(target.getHealth() < before, "这一脚没踢中，测不出站位 " + form);
        test.startSequence()
                .thenExecuteFor(SLIDE_TICKS, () -> highest[0] = Math.max(highest[0], target.getY()))
                .thenExecute(() -> {
                    double was = flat(start, actor.position());
                    double now = flat(target.position(), actor.position());
                    test.assertTrue(now > was + MOVED, "逼退：人没被推开 " + was + " → " + now + " " + form);
                    test.assertTrue(highest[0] - start.y < NOT_LIFTED,
                            "逼退：人被原版击退抛起来了，高出 " + (highest[0] - start.y) + " " + form);
                })
                .thenSucceed();
    }

    private static void lands(GameTestHelper test, String form, String group, String expected) {
        // 出腿的人平视对方躯干，这一脚要落在目录写的主组。
        listen();
        WanderingTrader actor = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        Cow target = cow(test, 0, APART);
        actor.lookAt(EntityAnchorArgument.Anchor.EYES,
                TechniquePlacementScope.gazePoint(actor, target, TechniquePlacementScope.Lean.LEVEL));
        actor.setYRot(FACING_SOUTH);
        actor.setYHeadRot(FACING_SOUTH);
        float before = target.getHealth();
        kick(actor, target, form, group);
        test.assertTrue(target.getHealth() < before, "这一脚没踢中，测不出落点 " + form);
        String landed = LANDINGS.get(target.getUUID());
        test.assertTrue(expected.equals(landed), "落点：平视这一脚落在 " + landed + "，目录写的是 " + expected + " " + form);
        test.succeed();
    }

    private static void kick(WanderingTrader actor, LivingEntity target, String form, String group) {
        // 从启动后的功法服务取这一式，按防重组挑出目录里那一下（同组几下取第一下），原样交给商人的肢击执行器。
        // 主线目录还是腿击时照样取得到，红的原因落在结算没发生上，不落在取不到这一下上。
        var registry = TechniqueFabric.service().registry();
        var definition = registry.findLatest(PREFIX + form).orElseThrow();
        var legRules = registry.books().stream().filter(book -> book.getId().equals(BOOK))
                .findFirst().orElseThrow().getLegRules();
        TechniqueEffect effect = definition.getEffectsList().stream()
                .filter(candidate -> group.equals(candidate.hasLimbStrike()
                        ? candidate.getLimbStrike().getDedupGroup() : candidate.getLegStrike().getDedupGroup()))
                .findFirst().orElseThrow(() -> new IllegalStateException(form + " 没有 " + group + " 这一下"));
        var intent = EffectIntent.newBuilder();
        if (effect.hasLimbStrike()) {
            intent.setLimbStrike(LimbStrikeIntent.newBuilder().setStrike(effect.getLimbStrike()).setLegRules(legRules));
        } else {
            intent.setLegStrike(LegStrikeIntent.newBuilder().setStrike(effect.getLegStrike()).setLegRules(legRules));
        }
        submit(actor, target, intent);
    }

    private static void submit(WanderingTrader actor, LivingEntity target, EffectIntent.Builder intent) {
        // 经类人正式效果宿主提交，点名这一个目标。
        String id = UUID.randomUUID().toString();
        EffectIntent effect = intent.setCastId(id).setEffectId(id).setTargetId(target.getStringUUID()).build();
        HumanoidTechniqueHost.prepare(actor).effects().submit(new TechniqueHost.EffectSubmission(id, effect));
    }

    private static LimbStrike bare(LimbStrike strike) {
        // 去掉本批新写的结算字段（落点、时机、站位、接续）。
        return strike.toBuilder().clearPlacement().clearTiming().clearShove().clearExploit().build();
    }

    private static LegStrike leg(LimbStrike strike) {
        // 腿击和肢击 1–14 号同号同义：按线格式原样还原成腿击。
        try {
            return LegStrike.parseFrom(strike.toByteArray());
        } catch (InvalidProtocolBufferException failure) {
            throw new IllegalStateException("肢击还原不成腿击", failure);
        }
    }

    private static WanderingTrader opponent(GameTestHelper test, WanderingTrader actor, double south, float yaw) {
        // 另一个会腿法的商人，把出腿的人当敌人（同伴互不相打，敌人才打得着），站在它身前或身后。
        WanderingTrader opponent = HumanoidPeddlerGameTest.kicker(test, HumanoidTier.TRUE_QI, ACTOR_X, ACTOR_Z);
        place(test, opponent, 0, south, yaw);
        opponent.setTarget(actor);
        opponent.getAttribute(Attributes.MAX_HEALTH).setBaseValue(TOUGH);
        opponent.setHealth(TOUGH);
        return opponent;
    }

    private static void cast(GameTestHelper test, WanderingTrader caster, String form) {
        // 学会这一式再起式，必须进起手段。
        var service = TechniqueFabric.service();
        var definition = service.registry().findLatest(PREFIX + form).orElseThrow();
        service.learn(caster.getUUID(), definition);
        CastRequest request = CastRequest.newBuilder()
                .setBodyId(HumanoidPeddlerGameTest.snapshot(caster).getId())
                .setCastId(UUID.randomUUID().toString())
                .setTechnique(TechniqueReference.newBuilder()
                        .setId(definition.getId()).setVersion(definition.getVersion()))
                .build();
        var outcome = service.cast(caster.getUUID(), request);
        test.assertTrue(outcome.getPhase() == CastPhase.WARMUP, "对手起式失败 " + form + "：" + outcome);
    }

    private static String window(LivingEntity entity) {
        // 此刻在起手（WINDUP）、收招（RECOVERY）还是都不在（NONE）；没在出式是空串。
        return TechniqueFabric.service().castWindow(entity.getUUID())
                .map(window -> window.window().name()).orElse("");
    }

    private static boolean downed(LivingEntity target) {
        // 倒地硬直还在。
        return TechniqueFabric.service().staggerRemainingMillis(target.getUUID(), StaggerKind.DOWN) > 0;
    }

    private static List<String> heard(LivingEntity near, Runnable strike) {
        // 只在这一下期间听结算音，只收响在这个人身上的。
        List<String> heard = new CopyOnWriteArrayList<>();
        try (var ignored = TechniqueSettleFeel.listen((name, at) -> {
            if (at.distanceTo(near.position()) < NEAR) {
                heard.add(name);
            }
        })) {
            strike.run();
        }
        return heard;
    }

    private static void listen() {
        // 落点在受伤入口里问得到；名单里的人报站不稳（腿伤）。都只登记一次。
        if (listening) {
            return;
        }
        listening = true;
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            TechniquePlacementScope.aimedGroup(entity, source)
                    .ifPresent(group -> LANDINGS.put(entity.getUUID(), group));
            return true;
        });
        TechniqueShoveScope.LEG_CAPABILITY.register(entity ->
                LAME.contains(entity.getUUID()) ? OptionalDouble.of(LAME_LEGS) : OptionalDouble.empty());
    }

    private static Cow cow(GameTestHelper test, double east, double south) {
        // 不动、不落、血给足的牛，站在出腿的人身前（south 为负在身后）。
        Cow cow = test.spawnWithNoFreeWill(EntityTypes.COW, new BlockPos(ACTOR_X, GROUND, ACTOR_Z));
        cow.setNoAi(true /* noAi */);
        cow.setNoGravity(true /* noGravity */);
        cow.getAttribute(Attributes.MAX_HEALTH).setBaseValue(TOUGH);
        cow.setHealth(TOUGH);
        place(test, cow, east, south, FACING_NORTH);
        return cow;
    }

    private static void place(GameTestHelper test, Mob mob, double east, double south, float yaw) {
        // 摆到出腿的人那一格的相对位置上。
        Vec3 origin = Vec3.atBottomCenterOf(test.absolutePos(new BlockPos(ACTOR_X, GROUND, ACTOR_Z)));
        mob.snapTo(origin.x + east, origin.y, origin.z + south, yaw, 0);
        mob.setYHeadRot(yaw);
        mob.setYBodyRot(yaw);
    }

    private static double flat(Vec3 a, Vec3 b) {
        // 水平距离。
        return Math.hypot(a.x - b.x, a.z - b.z);
    }
}
