package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.humanoid.server.TacticRules;
import dev.kizuna.meridian.humanoid.server.HumanoidBrainConfig;
import dev.kizuna.meridian.humanoid.server.HumanoidBodyGenerator;
import dev.kizuna.meridian.humanoid.server.Decision;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.humanoid.server.HumanoidVariant;
import dev.kizuna.meridian.inventory.MobInventories;
import dev.kizuna.meridian.inventory.MobInventory;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.world.TechniqueMovementSpeed;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.ActiveCast;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastOutcome;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastPhase;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastRequest;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.EffectIntent;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Hand;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.HorizontalDirection;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Impulse;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.ImpulseDirection;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.PresentationAction;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.PresentationIntent;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Quantity;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.StrikeShape;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueFailure;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueHostRequest;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueProgress;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueReference;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.Unit;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.WeaponStrike;
import dev.kizuna.meridian.technique.server.TechniqueCastEndReason;
import dev.kizuna.meridian.technique.server.TechniqueCastEnded;
import dev.kizuna.meridian.technique.server.TechniqueCastTimelines;
import dev.kizuna.meridian.technique.server.TechniqueHost;
import dev.kizuna.meridian.technique.server.TechniquePractice;
import dev.kizuna.meridian.technique.server.TechniqueProtocol;
import dev.kizuna.meridian.technique.server.TechniqueService;
import dev.kizuna.meridian.technique.server.TechniqueState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import dev.kizuna.playeranimation.mobs.MobAnimationServer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static dev.kizuna.meridian.humanoid.fabric.HumanoidGameTestTicks.DEFAULT_TIMEOUT;

/** 正式功法目录、身体宿主和类人大脑的完整装配回归；破门用例的批次只发破门卷。 */
public final class HumanoidTechniqueGameTest {
    private static final String TECHNIQUE_BATCH = "meridian_humanoid_test:technique";
    private static final double DEFAULT_STRIKE_START = 2.0;
    private static final double OUTSIDE_STRIKE_DISTANCE = 3.0;
    private static final double INSIDE_STRIKE_DISTANCE = 1.9;
    private static final double KNOCK_CATALOG_REACH = 3.0;
    private static final double BEYOND_CATALOG_REACH = 3.5;
    /** 默认兵器长度表里斧的长度：持兵器的式起手距离和判定一样加上它。 */
    private static final double AXE_LENGTH = 0.7;
    /** 区域每 600 刻入一次账，等两个窗口还有余。 */
    private static final int REGION_TIMEOUT = 2_400;
    private static final int REGION_FAR = 240_000;
    private static final double RETURN_TOLERANCE = 1e-6;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(HumanoidTechniqueGameTest.class);
    private static final double REACH_EPSILON = 1e-9;
    /** 来袭打击的出手距离；铁剑长 1、三叉戟长 1.6（默认兵器长度表）。 */
    private static final double SIDE_DEGREES = 90;
    private static final double INCOMING_STRIKE_DISTANCE = 2.0;
    /** 出手距离之外、加上剑长之内。 */
    private static final double SWORD_IN_REACH = 2.5;
    /** 出手距离加剑长之外、加三叉戟长之内。 */
    private static final double TRIDENT_ONLY_REACH = 3.3;
    private static final String DOOR_ALLOW_BATCH = "meridian_humanoid_test:door_allow";
    private static final String DOOR_DENY_BATCH = "meridian_humanoid_test:door_deny";
    private static final int ORIGIN = 2;
    private static final int TARGET_Z = 4;
    private static final int FLOOR_EDGE = 6;
    private static final int DEFAULT_DECISION_INTERVAL_TICKS = 10;
    private static final int DECISION_TICKS = DEFAULT_DECISION_INTERVAL_TICKS + 2;
    private static final int DECISION_CYCLES = 3;
    /** 原版刚认出目标、大脑还没有对手时，下一个 tick 补的那一次决策。 */
    private static final int CONTACT_DECISIONS = 1;
    private static final int VOLUME_SAMPLE_LIMIT = 1000;
    private static final int SHIELD_READY_TICKS = 6;
    private static final int KNOCK_HIT_TICKS = 25;
    private static final int EXHAUSTION_RETREAT_WAIT_TICKS = 80;
    /** 拉开距离以后等虚脱曲线走完；比 EXHAUSTION_MILLIS 折成的 tick 宽裕。 */
    private static final int RECOVERY_WAIT_TICKS = 100;
    private static final int CLEAVE_HIT_TICKS = 32;
    private static final int FOLLOW_UP_TICKS = 64;
    /** 承接窗口打开以后最多这么多 tick 就该接上：比例行决策的间隔短得多。 */
    private static final int FOLLOW_UP_PROMPT_TICKS = 3;
    private static final int RECOVERY_TICKS = 125;
    private static final int TEST_TIMEOUT = 220;
    private static final int UPPER_COUNT = 3;
    private static final long WANDERING_QI_EXPERIENCE = 300;
    private static final long TRUE_QI_EXPERIENCE = 900;
    private static final int MIDDLE_COUNT = 6;
    private static final long STAGGER_MILLIS = 200;
    private static final double STAGGER_MOVEMENT = 0.5;
    private static final float LIGHT_HIT = 0.2F;
    private static final float HEAVY_HIT = 4;
    private static final int ALL_COUNT = 8;
    private static final double TARGET_HEALTH = 1000;
    private static final double FAR_DISTANCE = 2.9;
    private static final double EXHAUSTED_RATIO = 0.6;
    /** 虚脱窗口留足：撤退决策和拉开距离都落在窗口里，断言本身不靠它数刻。 */
    private static final long EXHAUSTION_MILLIS = 3000;
    private static final double IMPULSE_SPEED = 4;
    private static final double IMPULSE_PER_TICK = IMPULSE_SPEED / 20;
    private static final double HIGH_TARGET_OFFSET = 4;
    private static final double TARGET_HORIZONTAL_OFFSET = 3;
    private static final double VERTICAL_VELOCITY = 0.4;
    private static final double EPSILON = 0.000001;
    private static final double MOVEMENT_MULTIPLIER = 0.4;
    /** 怪物的移速属性按 √倍率 改：原版怪物的地面加速度跟属性的平方成正比，实际移速才是倍率倍。 */
    private static final double MOB_CAST_ATTRIBUTE = Math.sqrt(MOVEMENT_MULTIPLIER);
    private static final double MOB_STAGGER_ATTRIBUTE = Math.sqrt(STAGGER_MOVEMENT);
    private static final long MILLIS_PER_TICK = 50;
    private static final long MILLIS_PER_SECOND = 1000;
    private static final int WALK_TICKS = (int) (MILLIS_PER_SECOND / MILLIS_PER_TICK);
    /** 不加输入先走几步，竖直速度落到站在地上的稳态，起步那一 tick 才按地面摩擦算。 */
    private static final int SETTLE_TICKS = 3;
    /** 原版客户端按住前进键时的前进输入：键位 1 乘 0.98。 */
    private static final float PLAYER_FORWARD_INPUT = 0.98F;
    /** 倍率 0.4 的 5%；不补偿时怪物只走原速的 0.16，和玩家差 0.24。 */
    private static final double DISTANCE_SHARE_TOLERANCE = 0.02;
    private static final Identifier PLAYER_CAST_MODIFIER =
            Identifier.fromNamespaceAndPath("meridian_humanoid_test", "player_cast");
    /** 寿元只剩 3 个 tick；检查放在第 6 个 tick，远早于劈门第 32 tick 的出手。 */
    private static final long LIFESPAN_LEFT_MILLIS = 3 * MILLIS_PER_TICK;
    private static final int LIFESPAN_END_TICKS = 6;
    private static final int FINISH_MARGIN_TICKS = 2;
    private static final String PREFIX = "meridian_door_breaker:";

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void brainThrottlesDecisionsAndSkipsMissingThreatAndActiveCast(GameTestHelper context) {
        // 手动推进原版实体年龄并直接调用大脑入口，数决策记录判断何时读身体决策；26.2 的目标选择器不再带性能分析器。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        mob.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        mob.setNoAi(false /* aiDisabled */);
        var goals = new GoalSelector();
        var targets = new GoalSelector();
        runDecisions(mob, goals, targets);
        context.assertTrue(HumanoidBrain.decisions(mob.getUUID()).isEmpty(), "无威胁时仍进入决策");
        mob.setTarget(target);
        stepBrain(mob, goals, targets);
        int contacted = HumanoidBrain.decisions(mob.getUUID()).size();
        context.assertTrue(contacted == CONTACT_DECISIONS, "认出目标后下一个 tick 没有补决策：" + contacted);
        runDecisions(mob, goals, targets);
        int decided = HumanoidBrain.decisions(mob.getUUID()).size();
        context.assertTrue(decided == CONTACT_DECISIONS + DECISION_CYCLES, "决策未按配置周期限流：" + decided);
        context.assertTrue(!progress(mob).hasActiveCast(), "无工具时意外施放");
        mob.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
        start(context, mob, "knock", target);
        context.assertTrue(HumanoidTechniqueHost.isCasting(mob), "施放未锁定");
        String castId = progress(mob).getActiveCast().getRequest().getCastId();
        var beforeLockedBody = snapshot(mob);
        runDecisions(mob, goals, targets);
        context.assertTrue(HumanoidBrain.decisions(mob.getUUID()).size() == decided, "施放中重复进入决策");
        context.assertTrue(snapshot(mob).equals(beforeLockedBody), "施放中重复准备或改变身体");
        context.assertTrue(progress(mob).getActiveCast().getRequest().getCastId().equals(castId), "施放被重复启动");
        mob.setNoAi(true /* aiDisabled */);
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void unloadAfterStopBeginsLeavesTechniqueServiceAlone(GameTestHelper context) {
        // 停服开始以后功法服务已经关了：这时卸载出招中的类人生物只放掉会话，不再找功法服务恢复
        // （原来每只生物抛一条「功法服务不可用」）。没在停服时卸载照旧把残留施放清掉。
        Vindicator mob = prepared(context);
        mob.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
        start(context, mob, "knock", target(context));
        String castId = progress(mob).getActiveCast().getRequest().getCastId();
        HumanoidFabric.stopping(true);
        try {
            HumanoidTechniqueHost.removed(mob);
        } finally {
            HumanoidFabric.stopping(false);
        }
        context.assertTrue(!HumanoidTechniqueHost.hasSession(mob), "停服中卸载没有放掉会话");
        context.assertTrue(progress(mob).getActiveCast().getRequest().getCastId().equals(castId),
                "停服中卸载还是去动了身体上的施放");
        HumanoidTechniqueHost.prepare(mob);
        context.assertTrue(!progress(mob).hasActiveCast(), "重新绑定没有清掉上次残留的施放");
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void closeStrikesStartWithinConfiguredDistance(GameTestHelper context) {
        // 目录里叩门的出手距离是三格，生物隔三格起手看着是隔空打人：默认配置下走到两格以内才起手；
        // 配置放宽到目录以上就照目录。持兵器的那一下和判定一样再加手上兵器的长度：拿铁斧的多出一个斧长。
        // 叩门要拿斧才学得来，空手不加长度由功法库的兵器长度用例验。
        Vindicator mob = prepared(context);
        HumanoidBrainConfig config = HumanoidBrain.config();
        TacticRules tactics = config.response().tactics();
        context.assertTrue(tactics.strikeStartDistance() == DEFAULT_STRIKE_START, "默认起手距离不是两格");
        mob.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
        context.assertTrue(Math.abs(startDistance(mob, "knock") - (DEFAULT_STRIKE_START + AXE_LENGTH)) < REACH_EPSILON,
                "拿铁斧时叩门的起手距离不是两格加斧长：" + startDistance(mob, "knock"));
        var relaxed = new TacticRules(tactics.reaction(), tactics.safeDistance(), tactics.corneredStandDistance(),
                BEYOND_CATALOG_REACH, tactics.kickStartDistance(), tactics.throwRange());
        var response = new HumanoidBrainConfig.ResponseRules(relaxed, config.response().assaultStandOff(),
                config.response().failureLimit(), config.response().failureBlockMillis(),
                config.response().armoredChestArmor());
        HumanoidBrain.configure(new HumanoidBrainConfig(config.schedule(), config.threat(), config.assessment(),
                response, config.volumes(), config.concurrency()));
        try {
            double relaxedStart = startDistance(mob, "knock");
            context.assertTrue(Math.abs(relaxedStart - (KNOCK_CATALOG_REACH + AXE_LENGTH)) < REACH_EPSILON,
                    "配置放宽后拿铁斧的叩门没有照目录的三格加斧长：" + relaxedStart);
        } finally {
            HumanoidBrain.configure(config);
        }
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void startDistanceUsesTheWeaponTheStrikeWillHold(GameTestHelper context) {
        // 起手距离加的是出招那只手上的兵器：斧在副手时功法库选副手，斧还在背囊时出招前换到主手；两种都要加一个斧长。
        Vindicator mob = prepared(context);
        mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        mob.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.IRON_AXE));
        double offHandStart = startDistance(mob, "knock");
        context.assertTrue(Math.abs(offHandStart - (DEFAULT_STRIKE_START + AXE_LENGTH)) < REACH_EPSILON,
                "斧在副手时叩门的起手距离没有加斧长：" + offHandStart);
        mob.setItemSlot(EquipmentSlot.OFFHAND, ItemStack.EMPTY);
        int inserted = MobInventories.inventory(mob).insert(new ItemStack(Items.IRON_AXE));
        context.assertTrue(inserted == 1, "卫道士背囊没有放入铁斧：" + inserted);
        double packedStart = startDistance(mob, "knock");
        context.assertTrue(Math.abs(packedStart - (DEFAULT_STRIKE_START + AXE_LENGTH)) < REACH_EPSILON,
                "斧在背囊时叩门的起手距离没有加斧长：" + packedStart);
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void incomingStrikeReachUsesTheCastersSelectedHand(GameTestHelper context) {
        // 对面起手选了副手，来袭打击的判定距离加的是副手兵器的长度，不看主手。
        Vec3 at = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(ORIGIN, ORIGIN, ORIGIN)));
        Zombie caster = standing(context, at);
        Zombie self = standing(context, at.add(0, 0, SWORD_IN_REACH));
        var strike = WeaponStrike.newBuilder()
                .setShape(StrikeShape.SINGLE_TARGET)
                .setDistance(Quantity.newBuilder().setValue(INCOMING_STRIKE_DISTANCE).setUnit(Unit.METER))
                .build();
        var offHandCast = ActiveCast.newBuilder().setSelectedHand(Hand.OFF_HAND).build();
        caster.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.IRON_SWORD));
        context.assertTrue(HumanoidStrikeEstimates.covers(self, caster, offHandCast, strike),
                "主手空、副手持剑起手，剑尖够得着的地方没算进来袭范围");
        caster.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.TRIDENT));
        self.snapTo(at.x, at.y, at.z + TRIDENT_ONLY_REACH, 0, 0);
        context.assertTrue(!HumanoidStrikeEstimates.covers(self, caster, offHandCast, strike),
                "副手持剑起手，却按主手三叉戟的长度算了来袭范围");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void incomingSideStrikeIsExpectedOnTheSideItSwingsTo(GameTestHelper context) {
        // 向右打、副手镜像的式：站在对面左手边的人，只在对面用副手出招时算挨得着。
        Vec3 at = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(ORIGIN, ORIGIN, ORIGIN)));
        Zombie caster = standing(context, at);
        Zombie self = standing(context, at.add(INCOMING_STRIKE_DISTANCE / 2, 0, 0));
        var strike = WeaponStrike.newBuilder()
                .setShape(StrikeShape.SECTOR)
                .setDistance(Quantity.newBuilder().setValue(INCOMING_STRIKE_DISTANCE).setUnit(Unit.METER))
                .setAngle(Quantity.newBuilder().setValue(SIDE_DEGREES).setUnit(Unit.DEGREE))
                .setFacingOffset(Quantity.newBuilder().setValue(SIDE_DEGREES).setUnit(Unit.DEGREE))
                .setMirrorByHand(true /* mirrorByHand */)
                .build();
        var offHand = ActiveCast.newBuilder().setSelectedHand(Hand.OFF_HAND).build();
        var mainHand = ActiveCast.newBuilder().setSelectedHand(Hand.MAIN_HAND).build();
        context.assertTrue(HumanoidStrikeEstimates.covers(self, caster, offHand, strike), "副手往左打，左边的人没当回事");
        context.assertTrue(!HumanoidStrikeEstimates.covers(self, caster, mainHand, strike), "主手往右打，左边的人也在躲");
        context.succeed();
    }

    private static Zombie standing(GameTestHelper context, Vec3 at) {
        // 不动的实体，朝 +z；只拿来摆位置和手上物品。
        Zombie zombie = EntityTypes.ZOMBIE.create(context.getLevel(), EntitySpawnReason.COMMAND);
        zombie.setNoAi(true /* aiDisabled */);
        zombie.snapTo(at.x, at.y, at.z, 0, 0);
        zombie.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        context.getLevel().addFreshEntity(zombie);
        return zombie;
    }

    private static double startDistance(Vindicator mob, String name) {
        // 大脑决策读的同一份候选：这一式生物走到多近才起手。
        return HumanoidRepertoires.read(mob, body(mob), Optional.empty(), technique -> false)
                .repertoire().strikes().stream()
                .filter(strike -> strike.technique().equals(PREFIX + name))
                .findFirst().orElseThrow().reach();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void brainDecidesTheMomentTheOpponentComesWithinStrikeDistance(GameTestHelper context) {
        // 对手还在起手距离外时的决策是接近；它一进起手距离，大脑不等十 tick 一次的例行节拍，当 tick 就再决策。
        // 等节拍的话两边对着走常常已经贴脸，原版近战抢在打击式前面。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        mob.setNoAi(false /* aiDisabled */);
        var goals = new GoalSelector();
        var targets = new GoalSelector();
        target.snapTo(mob.getX(), mob.getY(), mob.getZ() + OUTSIDE_STRIKE_DISTANCE);
        // 先空走一步让大脑接上手，再给目标：认出对手的下一个 tick 补一次决策。
        stepBrain(mob, goals, targets);
        mob.setTarget(target);
        stepBrain(mob, goals, targets);
        int contacted = HumanoidBrain.decisions(mob.getUUID()).size();
        context.assertTrue(contacted == CONTACT_DECISIONS && !progress(mob).hasActiveCast(),
                "对手在起手距离外，应当只做一次接近的决策：" + contacted);
        // 把实体年龄拨到刚过例行节拍：接下来两个 tick 都不在节拍上。
        int interval = HumanoidBrain.config().schedule().decisionIntervalTicks();
        mob.tickCount += interval - Math.floorMod(mob.tickCount + mob.getId(), interval);
        stepBrain(mob, goals, targets);
        context.assertTrue(HumanoidBrain.decisions(mob.getUUID()).size() == contacted, "对手没动、不在节拍上却决策了");
        target.snapTo(mob.getX(), mob.getY(), mob.getZ() + INSIDE_STRIKE_DISTANCE);
        stepBrain(mob, goals, targets);
        context.assertTrue(HumanoidBrain.decisions(mob.getUUID()).size() == contacted + 1,
                "对手进了起手距离，没有当 tick 补决策");
        context.assertTrue(progress(mob).hasActiveCast(), "对手进了起手距离，补的那次决策没有起手");
        mob.setNoAi(true /* aiDisabled */);
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    private static void runDecisions(Vindicator mob, GoalSelector goals, GoalSelector targets) {
        // 连续整周期覆盖任意实体相位，同步执行不混入世界里的原版 Goal。
        int interval = HumanoidBrain.config().schedule().decisionIntervalTicks();
        for (int tick = 0; tick < DECISION_CYCLES * interval; tick++) {
            stepBrain(mob, goals, targets);
        }
    }

    private static void stepBrain(Vindicator mob, GoalSelector goals, GoalSelector targets) {
        // 推进一个 tick 的实体年龄，调用一次大脑入口。
        mob.tickCount++;
        HumanoidBrain.tick(mob, goals, targets);
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void realAiCastsDamagesAndKeepsAxeDurability(GameTestHelper context) {
        // 只提供原版目标，让 serverAiStep 的真实接线自行选择和施放。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        float health = target.getHealth();
        ItemStack axe = mob.getMainHandItem();
        mob.setTarget(target);
        mob.setNoAi(false /* aiDisabled */);
        context.runAfterDelay(DECISION_TICKS, () -> {
            context.assertTrue(progress(mob).hasActiveCast(), "原版 AI 循环未启动功法");
            context.assertTrue(HumanoidTechniqueHost.isCasting(mob), "AI 起手没有记录施放");
            context.assertTrue(mob.getAttributeValue(Attributes.MOVEMENT_SPEED) > 0,
                    "AI 施放期间无法移动");
            assertPaRequest(context, mob);
            mob.setNoAi(true /* aiDisabled */);
            long elapsedMillis = HumanoidFabric.now().getElapsedMillis();
            long remainingMillis = progress(mob).getActiveCast().getRecoveryEndMillis() - elapsedMillis;
            long remainingTicks = remainingMillis / MILLIS_PER_TICK + FINISH_MARGIN_TICKS;
            context.runAfterDelay(remainingTicks, () -> {
                context.assertTrue(target.getHealth() < health, "真炁卫道士施放未造成真实伤害");
                context.assertTrue(axe.getDamageValue() == 0 && axe.getCount() == 1, "生物施放磨损或消耗了铁斧");
                context.assertTrue(!HumanoidTechniqueHost.isCasting(mob), "收势结束仍残留限速");
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void castSlowsMovementKeepsNavigationPlaysPaAndBlocksMelee(GameTestHelper context) {
        // 起手保留寻路与正数移速，PA 和原版攻击互斥，收势恢复原速。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        mob.setTarget(target);
        mob.getNavigation().moveTo(target, 1);
        double originalSpeed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        var path = mob.getNavigation().getPath();
        start(context, mob, "knock", target);
        context.assertTrue(mob.getNavigation().getPath() == path, "起手丢弃了原移动路径");
        assertPaRequest(context, mob);
        assertMovementSpeed(context, mob, originalSpeed * MOB_CAST_ATTRIBUTE);
        Vec3 position = mob.position();
        mob.setNoAi(false /* aiDisabled */);
        mob.setSpeed((float) mob.getAttributeValue(Attributes.MOVEMENT_SPEED));
        mob.travel(new Vec3(0, 0, 1));
        mob.setNoAi(true /* aiDisabled */);
        context.assertTrue(mob.position().distanceToSqr(position) > EPSILON, "限速期间没有实际移动");
        float health = target.getHealth();
        context.assertTrue(!mob.doHurtTarget(context.getLevel(), target) && target.getHealth() == health, "原版近战穿透施放锁");
        context.runAfterDelay(KNOCK_HIT_TICKS + 1, () -> {
            context.assertTrue(mob.swinging, "打击没有触发原版挥手");
            context.assertTrue(target.getHealth() < health, "打击没有实际伤害");
        });
        context.runAfterDelay(RECOVERY_TICKS, () -> {
            context.assertTrue(!HumanoidTechniqueHost.isCasting(mob) && !mob.isAggressive(), "收势后姿势未清理");
            context.assertTrue(MobAnimationServer.snapshot(mob).isEmpty(), "收势后未停止 PA 动作");
            assertMovementSpeed(context, mob, originalSpeed);
            context.succeed();
        });
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void closeStrikeStandsUntilActiveEndThenFollowsAtCastSpeed(GameTestHelper context) {
        // 出手段结束前站定保住首击距离；收式阶段照当前指令跟上对手，速度仍是这一式的施放移动倍率。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        double originalSpeed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        mob.setTarget(target);
        start(context, mob, "knock", target);
        engageDuringCast(context, mob);
        Vec3 far = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(ORIGIN, ORIGIN, FLOOR_EDGE)));
        mob.getNavigation().moveTo(far.x, far.y, far.z, 1);
        context.assertTrue(mob.getNavigation().isInProgress(), "夹具没有给出原路径");
        HumanoidBrain.move(mob, HumanoidGoalAdapter.SPEEDS);
        context.assertTrue(mob.getNavigation().isDone(), "出手段结束前没有站定");
        var cast = progress(mob).getActiveCast();
        long untilRecovery = cast.getActiveEndMillis() - HumanoidFabric.now().getElapsedMillis();
        context.runAfterDelay(untilRecovery / MILLIS_PER_TICK + FINISH_MARGIN_TICKS, () -> {
            long now = HumanoidFabric.now().getElapsedMillis();
            context.assertTrue(now < cast.getRecoveryEndMillis(), "等待越过了收式阶段");
            target.snapTo(far.x, far.y, far.z, 0, 0);
            HumanoidBrain.move(mob, HumanoidGoalAdapter.SPEEDS);
            context.assertTrue(mob.getNavigation().isInProgress(), "收式阶段没有跟上对手");
            assertMovementSpeed(context, mob, originalSpeed * MOB_CAST_ATTRIBUTE);
            context.succeed();
        });
    }

    private static void engageDuringCast(GameTestHelper context, Vindicator mob) {
        // 施放中走一次正式大脑入口：只记下对手、不重新决策，移动入口才有对手可跟。
        mob.setNoAi(false /* aiDisabled */);
        alignDecisionPhase(mob);
        mob.tickCount++;
        HumanoidBrain.tick(mob, new GoalSelector(), new GoalSelector());
        mob.setNoAi(true /* aiDisabled */);
        context.assertTrue(HumanoidBrain.opponent(mob).isPresent(), "施放中没有记下对手");
        context.assertTrue(HumanoidBrain.decisions(mob.getUUID()).isEmpty(), "施放中重新决策");
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void castWalksSameShareOfFullSpeedDistanceAsPlayer(GameTestHelper context) {
        // 同一施放倍率下各走一秒：怪物施放中走的距离占原速距离的比例，要和玩家按同一倍率走的比例接近。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        Player player = context.makeMockPlayer(GameType.SURVIVAL);
        double mobFull = mobWalkedBlocks(context, mob);
        double playerFull = playerWalkedBlocks(context, player);
        start(context, mob, "knock", target);
        var playerCast = TechniqueMovementSpeed.modifier(player, PLAYER_CAST_MODIFIER, MOVEMENT_MULTIPLIER);
        player.getAttribute(Attributes.MOVEMENT_SPEED).addTransientModifier(playerCast);
        double mobShare = mobWalkedBlocks(context, mob) / mobFull;
        double playerShare = playerWalkedBlocks(context, player) / playerFull;
        context.assertTrue(Math.abs(playerShare - MOVEMENT_MULTIPLIER) < DISTANCE_SHARE_TOLERANCE,
                "夹具里的玩家没有按倍率走：" + playerShare);
        context.assertTrue(Math.abs(mobShare - playerShare) < DISTANCE_SHARE_TOLERANCE,
                "同一倍率下怪物和玩家走的距离比不同：怪物 " + mobShare + "，玩家 " + playerShare);
        HumanoidTechniqueHost.removed(mob);
        context.succeed();
    }

    private static double mobWalkedBlocks(GameTestHelper context, Vindicator mob) {
        // 照原版怪物每 tick 的顺序：MoveControl 按移速属性设速度和前进输入，再按这份输入走一步；走完放回原位。
        Vec3 home = mob.position();
        float homeYaw = mob.getYRot();
        Vec3 start = settled(context, mob);
        Vec3 laneEnd = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(0, ORIGIN, FLOOR_EDGE)));
        for (int tick = 0; tick < WALK_TICKS; tick++) {
            mob.getMoveControl().setWantedPosition(laneEnd.x, laneEnd.y, laneEnd.z, 1);
            mob.getMoveControl().tick();
            mob.travel(new Vec3(mob.xxa, mob.yya, mob.zza));
        }
        double walked = mob.position().subtract(start).horizontalDistance();
        context.assertTrue(walked < laneEnd.subtract(start).horizontalDistance(), "一秒走出了跑道：" + walked);
        mob.snapTo(home.x, home.y, home.z, homeYaw, mob.getXRot());
        mob.setDeltaMovement(Vec3.ZERO);
        mob.setZza(0);
        return walked;
    }

    private static double playerWalkedBlocks(GameTestHelper context, Player player) {
        // 照原版玩家每 tick 的顺序：速度取移速属性，前进输入是客户端按住前进键的固定值。
        Vec3 start = settled(context, player);
        Vec3 input = new Vec3(0, 0, PLAYER_FORWARD_INPUT);
        for (int tick = 0; tick < WALK_TICKS; tick++) {
            player.setSpeed((float) player.getAttributeValue(Attributes.MOVEMENT_SPEED));
            player.travel(input);
        }
        return player.position().subtract(start).horizontalDistance();
    }

    private static Vec3 settled(GameTestHelper context, LivingEntity entity) {
        // 放到跑道起点、朝跑道方向（正 z），不加输入走几步站稳在地上，返回站稳后的起点。
        Vec3 start = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(0, ORIGIN, 0)));
        entity.snapTo(start.x, start.y, start.z, 0, 0);
        entity.setDeltaMovement(Vec3.ZERO);
        for (int tick = 0; tick < SETTLE_TICKS; tick++) {
            entity.travel(Vec3.ZERO);
        }
        context.assertTrue(entity.onGround(), "跑道起点没有站在地上");
        return entity.position();
    }

    private static void assertMovementSpeed(GameTestHelper context, Vindicator mob, double expected) {
        // 实际原版移动属性必须为正，结束时需精确恢复起手前值。
        double speed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        context.assertTrue(speed > 0 && Math.abs(speed - expected) < EPSILON, "类人移动倍率或清理错误");
    }

    private static void assertPaRequest(GameTestHelper context, Vindicator mob) {
        // 验证正式服务端同步登记，追踪者收到的是这一式自己的片段与原始起播时刻。
        var requests = MobAnimationServer.snapshot(mob);
        int entityId = mob.getId();
        var active = progress(mob).getActiveCast();
        String expected = "door_breaker_" + active.getRequest().getTechnique().getId().substring(PREFIX.length());
        boolean requested = requests.stream().anyMatch(request -> {
            var play = request.getPlay();
            return play.getAnimationId().equals(expected)
                    && play.getEntityId() == entityId && play.hasStartTick();
        });
        context.assertTrue(requested, "功法没有下发对应 PA 请求：" + expected);
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void undeliveredPresentationSendsNoPaRequest(GameTestHelper context) {
        // 目录写了表现、PA 索引里还没有这段动作的不登记也不下发，客户端就不会逐次报 ANIMATION_NOT_FOUND；
        // 已交付的破门叩门照常下发。未交付的用一个永远不会进 PA 索引的 ID，不拿真实目录里的式：
        // 那几段（尸修的纵、猪灵的服金和铸金）补进 PA 以后这条用例不该跟着变。
        Vindicator mob = prepared(context);
        var presentation = new HumanoidTechniquePresentation();
        presentation.apply(mob, presentationIntent(context, "meridian_humanoid_test:never_delivered"));
        context.assertTrue(MobAnimationServer.snapshot(mob).isEmpty(),
                "未交付的动作下发了 PA 请求：" + MobAnimationServer.snapshot(mob));
        presentation.apply(mob, presentationIntent(context, "meridian_door_breaker:door_breaker_knock"));
        boolean played = MobAnimationServer.snapshot(mob).stream()
                .anyMatch(request -> request.getPlay().getAnimationId().equals("door_breaker_knock"));
        context.assertTrue(played, "已交付的叩门没有下发 PA 请求：" + MobAnimationServer.snapshot(mob));
        presentation.stopAll(mob);
        mob.discard();
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void leftHandedMobsTakeTheOppositeSideClip(GameTestHelper context) {
        // PA 会把惯用左手的整段剪辑镜像：往左挪时取右侧那段，镜像后才朝左。姿势和位移一致由 Human 的用例核对。
        Vindicator mob = prepared(context);
        mob.setYRot(0);
        var toLeft = HorizontalDirection.newBuilder().setX(1).build();
        for (boolean leftHanded : new boolean[] {false, true}) {
            mob.setLeftHanded(leftHanded);
            String side = leftHanded ? "right" : "left";
            for (var clips : Map.of("meridian_story:xunxi_side_step", "xunxi_side_step_",
                    "meridian_basic_techniques:technique_dash", "technique_dash_").entrySet()) {
                var presentation = new HumanoidTechniquePresentation();
                var intent = presentationIntent(context, clips.getKey()).toBuilder().setDirection(toLeft).build();
                presentation.apply(mob, intent);
                var played = MobAnimationServer.snapshot(mob).stream()
                        .map(request -> request.getPlay().getAnimationId()).toList();
                context.assertTrue(played.equals(List.of(clips.getValue() + side)),
                        "惯用左手=" + leftHanded + " 往左挪播了 " + played);
                presentation.stopAll(mob);
            }
        }
        mob.discard();
        context.succeed();
    }

    private static EffectIntent presentationIntent(GameTestHelper context, String presentation) {
        // 按权威时钟当刻起播，不带迟到。
        long nowMillis = context.getLevel().getServer().overworld().getGameTime() * MILLIS_PER_TICK;
        return EffectIntent.newBuilder()
                .setCastId("presentation/" + presentation)
                .setEffectId("presentation/" + presentation)
                .setScheduledMillis(nowMillis)
                .setPresentation(PresentationIntent.newBuilder().setId(presentation).setAction(PresentationAction.START))
                .build();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void allDoorAnimationsUseSelectedHandAndServerStartTick(GameTestHelper context) {
        // 六种出招均从正式功法服务进入 Mobs-Addon 的追踪同步状态。
        LivingEntity target = target(context);
        for (String move : new String[]{"knock", "cleave", "ram"}) {
            for (InteractionHand hand : InteractionHand.values()) {
                Vindicator mob = prepared(context);
                mob.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                mob.setItemInHand(hand, new ItemStack(Items.IRON_AXE));
                long startTick = context.getLevel().getGameTime();
                start(context, mob, move, target);
                String suffix = "";
                if (hand == InteractionHand.OFF_HAND) {
                    suffix = "_off";
                }
                String expected = "door_breaker_" + move + suffix;
                var plays = MobAnimationServer.snapshot(mob);
                context.assertTrue(plays.stream().anyMatch(request -> {
                    var play = request.getPlay();
                    return play.getAnimationId().equals(expected) && play.getEntityId() == mob.getId()
                            && play.hasStartTick() && play.getStartTick() == startTick;
                }), "类人未同步正确片段与起点：" + expected + " / " + plays);
                HumanoidTechniqueHost.removed(mob);
                mob.discard();
            }
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void foreignDoorBreakerCannotUseBackpackJunk(GameTestHelper context) {
        // 破门斩只能从背囊取合规斧类，普通方块不能补位。
        Vindicator mob = prepared(context);
        MobInventory inventory = MobInventories.inventory(mob);
        for (int slot = 0; slot < MobInventory.SIZE; slot++) {
            inventory.extract(slot, 64);
        }
        mob.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        context.assertTrue(inventory.insert(new ItemStack(Items.COBBLESTONE)) == 1,
                "背囊没有放入破门杂物夹具");
        context.assertTrue(progress(mob).getKnownList().stream()
                .anyMatch(known -> known.getTechnique().getId().equals(PREFIX + "cleave")),
                "破门批次没有固定授予破门式");
        var readout = HumanoidRepertoires.read(mob, body(mob), Optional.empty(), ignored -> false);
        boolean cleaveAvailable = readout.strikes().stream()
                .anyMatch(known -> known.getTechnique().getId().equals(PREFIX + "cleave"));
        context.assertTrue(!cleaveAvailable, "普通方块进入了破门式候选：" + readout.strikes());
        context.succeed();
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = DOOR_ALLOW_BATCH)
    public void cleavesWoodenDoorWhenMobGriefingEnabled(GameTestHelper context) {
        // 世界规则开启时用真实破门式同时移除上下门扇。
        doorCast(context, DoorRule.ALLOW);
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = DOOR_DENY_BATCH)
    public void preservesWoodenDoorWhenMobGriefingDisabled(GameTestHelper context) {
        // 世界规则关闭时仍完成施放，但不得破坏木门。
        doorCast(context, DoorRule.DENY);
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void shieldingTargetPrioritizesHook(GameTestHelper context) {
        // 生物目标实际举盾达到原版格挡延迟后，情境选择必须优先破盾。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        target.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.SHIELD));
        target.startUsingItem(InteractionHand.OFF_HAND);
        context.runAfterDelay(SHIELD_READY_TICKS, () -> {
            context.assertTrue(target.isBlocking(), "测试目标未进入真实举盾状态");
            selected(context, mob, target, "hook");
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void surroundedPrioritizesSweepAndBystandersDoNotCount(GameTestHelper context) {
        // 近身的同伴与路人都不算围攻；两个以我为目标的近身敌人才触发横扫优先。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        var ally = context.spawn(EntityTypes.PILLAGER, ORIGIN + 1, ORIGIN, ORIGIN);
        ally.setNoAi(true /* aiDisabled */);
        var bystander = context.spawn(EntityTypes.COW, ORIGIN - 1, ORIGIN, ORIGIN + 1);
        bystander.setNoAi(true /* aiDisabled */);
        selected(context, mob, target, "cleave");
        var first = context.spawn(EntityTypes.ZOMBIE, ORIGIN - 1, ORIGIN, ORIGIN);
        var second = context.spawn(EntityTypes.ZOMBIE, ORIGIN + 1, ORIGIN, ORIGIN - 1);
        for (Zombie hunter : new Zombie[]{first, second}) {
            hunter.setNoAi(true /* aiDisabled */);
            hunter.setTarget(mob);
        }
        selected(context, mob, target, "sweep");
        first.discard();
        second.discard();
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void pursuedPrioritizesCloseAndPressureAvoidsLongWarmup(GameTestHelper context) {
        // 相对运动识别追赶；远目标与当前受伤分别排除长起手。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        Vec3 away = mob.position().subtract(target.position()).normalize();
        mob.setDeltaMovement(away);
        target.setDeltaMovement(away);
        selected(context, mob, target, "close");
        mob.setDeltaMovement(Vec3.ZERO);
        target.setDeltaMovement(Vec3.ZERO);
        target.setPos(mob.position().add(0, 0, FAR_DISTANCE));
        shortWarmup(context, mob, target);
        target.setPos(mob.position().add(0, 0, 1));
        mob.hurtTime = DECISION_TICKS;
        shortWarmup(context, mob, target);
        context.succeed();
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void finaleOnlySelectedInsideRealFollowUpWindow(GameTestHelper context) {
        // 万门起手必须承接真实破门记录，窗口前拒绝且窗口内缩短起手。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        double originalSpeed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        TechniqueFabric.service().learn(mob.getUUID(), PREFIX + "lower");
        CastOutcome rejected = cast(mob, "finale", target);
        context.assertTrue(rejected.getPhase() != CastPhase.WARMUP, "没有承接记录却施放万门");
        start(context, mob, "cleave", target);
        context.assertTrue(HumanoidBrain.topStrike(mob, target, body(mob)).isEmpty(), "破门起手阶段出现承接候选");
        context.runAfterDelay(FOLLOW_UP_TICKS, () -> {
            selected(context, mob, target, "finale");
            start(context, mob, "finale", target);
            assertMovementSpeed(context, mob, originalSpeed * MOB_CAST_ATTRIBUTE);
            var active = progress(mob).getActiveCast();
            long fullWarmup = TechniqueFabric.service().registry().find(reference("finale"))
                    .orElseThrow().getPhases().getWarmupMillis();
            context.assertTrue(active.getWarmupEndMillis() - active.getStartedMillis() < fullWarmup,
                    "承接未缩短万门起手");
            var stagger = new TechniqueService.Stagger(STAGGER_MILLIS, STAGGER_MOVEMENT);
            TechniqueFabric.service().stagger(mob.getUUID(), stagger);
            assertMovementSpeed(context, mob, originalSpeed * MOB_STAGGER_ATTRIBUTE);
            context.assertTrue(!HumanoidTechniqueHost.isCasting(mob), "承接后打断残留施放状态");
            HumanoidTechniqueHost.removed(mob);
            context.succeed();
        });
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void brainTakesTheFollowUpWhenItsWindowOpens(GameTestHelper context) {
        // 劈门后面能接万门一斩：承接窗口一开，大脑就补一次决策把它接上，不等十 tick 一次的例行节拍；
        // 自己还在施放、对手没在出招时，例行决策照旧不动。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        TechniqueFabric.service().learn(mob.getUUID(), PREFIX + "lower");
        mob.setTarget(target);
        start(context, mob, "cleave", target);
        mob.setNoAi(false /* aiDisabled */);
        var body = body(mob);
        long now = body.settledAt().elapsedMillis();
        var cleave = TechniqueState.read(body).getActiveCast();
        long opens = TechniqueCastTimelines.status(TechniqueFabric.service().registry(), body, now)
                .getFollowUpsList().stream()
                .filter(hint -> hint.getTechniqueId().equals(PREFIX + "finale"))
                .mapToLong(hint -> cleave.getStartedMillis() + hint.getOpenMillis())
                .findFirst().orElseThrow();
        long untilOpen = (opens - now) / MILLIS_PER_TICK;
        context.runAfterDelay(untilOpen - 1, () -> {
            context.assertTrue(progress(mob).getActiveCast().getRequest().getCastId()
                    .equals(cleave.getRequest().getCastId()), "窗口还没开，劈门就被换掉了");
            context.runAfterDelay(1 + FOLLOW_UP_PROMPT_TICKS, () -> {
                var active = progress(mob).getActiveCast();
                context.assertTrue(active.getRequest().getTechnique().equals(reference("finale")),
                        "承接窗口打开 " + FOLLOW_UP_PROMPT_TICKS + " tick 以后还没接上万门一斩：" + active.getRequest());
                mob.setNoAi(true /* aiDisabled */);
                HumanoidTechniqueHost.removed(mob);
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void cleaveWarmupInterruptedOnlyByStaggeringHit(GameTestHelper context) {
        // 与玩家同一伤害入口：轻击低于僵直门槛不打断破门起手，重击打断、减速并拒绝新式。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        Zombie attacker = context.spawn(EntityTypes.ZOMBIE, FLOOR_EDGE, ORIGIN, FLOOR_EDGE);
        attacker.setNoAi(true /* aiDisabled */);
        double originalSpeed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        try {
            start(context, mob, "cleave", target);
            mob.hurt(mob.damageSources().mobAttack(attacker), LIGHT_HIT);
            context.assertTrue(HumanoidTechniqueHost.isCasting(mob), "低于门槛的轻击打断了起手");
            context.assertTrue(TechniqueFabric.service().staggerRemainingMillis(mob.getUUID()) == 0, "轻击产生了僵直");
            mob.invulnerableTime = 0;
            mob.hurt(mob.damageSources().mobAttack(attacker), HEAVY_HIT);
            context.assertTrue(!HumanoidTechniqueHost.isCasting(mob), "僵直重击没有打断起手");
            context.assertTrue(TechniqueFabric.service().staggerRemainingMillis(mob.getUUID()) > 0, "重击没有僵直");
            assertMovementSpeed(context, mob, originalSpeed * MOB_STAGGER_ATTRIBUTE);
            var rejected = cast(mob, "knock", target);
            context.assertTrue(rejected.getFailure() == TechniqueFailure.STAGGERED, "僵直中仍可起式：" + rejected);
        } finally {
            attacker.discard();
            HumanoidTechniqueHost.removed(mob);
        }
        context.succeed();
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void bothArmsExhaustedAvoidsCombatAndRecovers(GameTestHelper context) {
        // 用真实能力曲线模拟两臂虚脱，大脑撤退、禁止原版近战，曲线结束后力量比恢复。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        target.setPos(mob.position().add(0, 0, -1));
        double initialDistance = mob.distanceTo(target);
        HumanoidTechniqueHost.removed(mob);
        BodyMessages.BodySnapshot exhausted = exhaustedBody(snapshot(mob));
        bind(mob, exhausted);
        mob.setTarget(target);
        // 大脑在放开 AI 后的第一个 tick 就决策。否则首次决策前原版近战会先把卫道士走到牛身上，
        // 第一段退路只比当时的距离多一格，停下时不到判定线，要等下一轮决策才拉开，那时虚脱可能已经结束。
        alignDecisionPhase(mob);
        mob.setNoAi(false /* aiDisabled */);
        double exhaustedRatio = HumanoidBrain.config().assessment().retreat().armStrengthRatio();
        double boundRatio = HumanoidFighters.condition(body(mob)).armStrengthRatio();
        context.assertTrue(boundRatio < exhaustedRatio, "双臂曲线未降低有效力量：" + boundRatio);
        context.runAfterDelay(1, () -> awaitExhaustionRetreat(context, mob, target, initialDistance, exhaustedRatio,
                EXHAUSTION_RETREAT_WAIT_TICKS));
    }

    private static void alignDecisionPhase(Mob mob) {
        // 测试夹具固定下一次大脑决策相位，实体 ID 不影响虚脱窗口内的真实行为。
        int interval = HumanoidBrain.config().schedule().decisionIntervalTicks();
        mob.tickCount = Math.floorMod(-mob.getId() - 1, interval);
    }

    private static void awaitExhaustionRetreat(GameTestHelper context, Vindicator mob, LivingEntity target,
                                               double initialDistance, double exhaustedRatio, int remainingTicks) {
        // 按状态等：撤退决策一出现就在虚脱里查近战和功法，不等拉开距离；拉开要几个 tick 与虚脱还剩多久无关。
        boolean evasion = HumanoidBrain.decisions(mob.getUUID()).stream()
                .anyMatch(logged -> logged.decision().action() == Decision.Action.RETREAT
                        || logged.decision().action() == Decision.Action.KITE);
        if (evasion) {
            double armRatio = HumanoidFighters.condition(body(mob)).armStrengthRatio();
            context.assertTrue(armRatio < exhaustedRatio, "撤退决策出现时能力已恢复：" + armRatio);
            context.assertTrue(HumanoidBrain.blocksMelee(mob) && !mob.doHurtTarget(context.getLevel(), target),
                    "虚脱期间仍可近战");
            context.assertTrue(!progress(mob).hasActiveCast(), "虚脱期间仍开始功法");
            awaitRetreatDistance(context, mob, target, initialDistance, exhaustedRatio, remainingTicks);
            return;
        }
        if (remainingTicks == 0) {
            context.fail("虚脱期间没有撤退决策；target=" + mob.getTarget() + "; pos=" + mob.position()
                    + "; decisions=" + HumanoidBrain.decisions(mob.getUUID()));
            return;
        }
        context.runAfterDelay(1, () -> awaitExhaustionRetreat(context, mob, target, initialDistance,
                exhaustedRatio, remainingTicks - 1));
    }

    private static void awaitRetreatDistance(GameTestHelper context, Vindicator mob, LivingEntity target,
                                             double initialDistance, double exhaustedRatio, int remainingTicks) {
        // 撤退决策要真走出一段，不只是记在决策日志里。
        if (mob.distanceTo(target) > initialDistance + 1) {
            awaitRecovery(context, mob, exhaustedRatio, RECOVERY_WAIT_TICKS);
            return;
        }
        if (remainingTicks == 0) {
            context.fail("虚脱后没有实际拉开距离；target=" + mob.getTarget() + "; pos=" + mob.position()
                    + "; decisions=" + HumanoidBrain.decisions(mob.getUUID()));
            return;
        }
        context.runAfterDelay(1, () -> awaitRetreatDistance(context, mob, target, initialDistance,
                exhaustedRatio, remainingTicks - 1));
    }

    private static void awaitRecovery(GameTestHelper context, Vindicator mob, double exhaustedRatio,
                                      int remainingTicks) {
        // 等曲线走完、力量比回到撤退线以上，随后清理实体身体会话。
        double armRatio = HumanoidFighters.condition(body(mob)).armStrengthRatio();
        if (armRatio >= exhaustedRatio) {
            mob.setNoAi(true /* aiDisabled */);
            HumanoidTechniqueHost.removed(mob);
            context.succeed();
            return;
        }
        if (remainingTicks == 0) {
            context.fail("能力曲线结束后仍判为虚脱：" + armRatio);
            return;
        }
        context.runAfterDelay(1, () -> awaitRecovery(context, mob, exhaustedRatio, remainingTicks - 1));
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void unloadAndReloadClearsCastWithoutOfflineHit(GameTestHelper context) {
        // 写出仍在起手的 NBT，卸载后恢复旧快照也只能解锁，不能补发伤害。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        float health = target.getHealth();
        start(context, mob, "cleave", target);
        CompoundTag saved = HumanoidEntityNbt.save(mob);
        mob.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        context.assertTrue(!HumanoidTechniqueHost.isCasting(mob) && !mob.isAggressive(), "卸载未清理施放");
        var restored = EntityTypes.VINDICATOR.create(context.getLevel(), EntitySpawnReason.LOAD);
        HumanoidEntityNbt.load(restored, saved);
        context.getLevel().addFreshEntity(restored);
        HumanoidTechniqueHost.prepare(restored);
        context.assertTrue(!progress(restored).hasActiveCast() && !HumanoidTechniqueHost.isCasting(restored),
                "恢复仍保留过期施放");
        context.assertTrue(restored.getAttributeValue(Attributes.MOVEMENT_SPEED) > 0,
                "恢复没有解除属性锁");
        context.runAfterDelay(RECOVERY_TICKS, () -> {
            context.assertTrue(target.getHealth() == health, "恢复补发了离线伤害");
            context.succeed();
        });
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void chunkUnloadClearsCastAndReloadedMobGetsBrainGoals(GameTestHelper context) {
        // 真实的区块卸载和生物过传送门不调 Entity.remove，只调 setRemoved；会话、施放和大脑状态同样要清，
        // 读档出来的同 UUID 新对象才会重新装上大脑的 Goal。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        mob.setNoAi(false /* aiDisabled */);
        var firstGoals = new GoalSelector();
        HumanoidBrain.tick(mob, firstGoals, new GoalSelector());
        context.assertTrue(firstGoals.getAvailableGoals().size() == 1, "测试前提：卸载前大脑没有装 Goal");
        start(context, mob, "cleave", target);
        CompoundTag saved = HumanoidEntityNbt.save(mob);
        mob.setRemoved(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        context.assertTrue(!HumanoidTechniqueHost.hasSession(mob) && !HumanoidTechniqueHost.isCasting(mob),
                "区块卸载没有清掉会话和施放");
        var restored = EntityTypes.VINDICATOR.create(context.getLevel(), EntitySpawnReason.LOAD);
        HumanoidEntityNbt.load(restored, saved);
        context.getLevel().addFreshEntity(restored);
        var goals = new GoalSelector();
        var targets = new GoalSelector();
        HumanoidBrain.tick(restored, goals, targets);
        context.assertTrue(goals.getAvailableGoals().size() == 1 && targets.getAvailableGoals().size() == 1,
                "重载出来的新对象没有装上大脑的 Goal：" + goals.getAvailableGoals().size() + " / "
                        + targets.getAvailableGoals().size());
        restored.setNoAi(true /* aiDisabled */);
        HumanoidTechniqueHost.removed(restored);
        context.succeed();
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void lifespanEndingDuringWarmupEndsCastAtOnce(GameTestHelper context) {
        // 寿元在长起手中途用完，期间没有别的到期事件：施放要在寿元终点前后就以 DIED 结束，不能等到出手那一刻。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        HumanoidTechniqueHost.removed(mob);
        bind(mob, shortLived(snapshot(mob), LIFESPAN_LEFT_MILLIS));
        HumanoidTechniqueHost.prepare(mob);
        var ended = new ArrayList<TechniqueCastEnded>();
        Consumer<TechniqueCastEnded> listener = event -> {
            if (event.entityUuid().equals(mob.getUUID())) {
                ended.add(event);
            }
        };
        TechniqueFabric.service().addCastEndListener(listener);
        start(context, mob, "cleave", target);
        context.runAfterDelay(LIFESPAN_END_TICKS, () -> {
            TechniqueFabric.service().removeCastEndListener(listener);
            context.assertTrue(ended.size() == 1 && ended.get(0).reason() == TechniqueCastEndReason.DIED,
                    "寿元用完后施放没有立即以死亡结束：" + ended);
            context.assertTrue(snapshot(mob).getVitality().getDead(), "寿元用完没有提交死亡");
            mob.discard();
            context.succeed();
        });
    }

    private static BodyMessages.BodySnapshot shortLived(BodyMessages.BodySnapshot body, long leftMillis) {
        // 把寿命上限压到只剩这么多毫秒；年龄和已耗寿元不动，身体仍是活的。
        var vitality = body.getVitality();
        double limit = vitality.getAgeSeconds() + vitality.getSpentLifespanSeconds()
                + leftMillis / (double) MILLIS_PER_SECOND;
        return body.toBuilder().setVitality(vitality.toBuilder().setLifespanLimitSeconds(limit)).build();
    }

    @GameTest(maxTicks = TEST_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void deathDuringWarmupClearsCastPoseAndMovement(GameTestHelper context) {
        // 使用原版死亡回调贯穿权威死体结算和功法恢复，不仅移除测试缓存。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        start(context, mob, "cleave", target);
        float health = target.getHealth();
        mob.die(context.getLevel().damageSources().genericKill());
        context.assertTrue(snapshot(mob).getVitality().getDead(), "死亡未提交到身体");
        context.assertTrue(!progress(mob).hasActiveCast() && !HumanoidTechniqueHost.isCasting(mob),
                "死亡残留施放或锁");
        context.assertTrue(!mob.isAggressive(), "死亡残留举斧姿势");
        context.assertTrue(mob.getAttributeValue(Attributes.MOVEMENT_SPEED) > 0,
                "死亡没有解除属性锁");
        context.runAfterDelay(RECOVERY_TICKS, () -> {
            context.assertTrue(target.getHealth() == health, "死后仍执行功法伤害");
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void generatedVindicatorsLearnVolumesFromBrainTable(GameTestHelper context) {
        // 游炁只学上卷；真炁按大脑学卷表逐 UUID 分配，分到下卷与未分到的各验一个。
        Vindicator wandering = generated(context, HumanoidVariant.WANDERING_QI, UUID.randomUUID());
        HumanoidTechniqueHost.prepare(wandering);
        context.assertTrue(progress(wandering).getKnownCount() == UPPER_COUNT, "游炁未只学上卷");
        for (LowerVolume lower : LowerVolume.values()) {
            Vindicator mob = generated(context, HumanoidVariant.TRUE_QI, sample(lower));
            HumanoidTechniqueHost.prepare(mob);
            int expected = lower == LowerVolume.GRANTED ? ALL_COUNT : MIDDLE_COUNT;
            int known = progress(mob).getKnownCount();
            context.assertTrue(known == expected, "真炁学卷与大脑表不符：" + lower + " / " + known);
            var before = progress(mob).getKnownList();
            HumanoidTechniqueHost.prepare(mob);
            context.assertTrue(progress(mob).getKnownList().equals(before), "重复绑定改变了已学卷");
            mob.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void generatedVindicatorsStartPracticeAtTheirTier(GameTestHelper context) {
        // 游炁学会的可练式从二级起、真炁从三级起；不开放练级的式没有经验，重新绑定不再改写。
        Vindicator wandering = generated(context, HumanoidVariant.WANDERING_QI, UUID.randomUUID());
        HumanoidTechniqueHost.prepare(wandering);
        assertStartingPractice(context, wandering, WANDERING_QI_EXPERIENCE);
        Vindicator trueQi = generated(context, HumanoidVariant.TRUE_QI, UUID.randomUUID());
        HumanoidTechniqueHost.prepare(trueQi);
        assertStartingPractice(context, trueQi, TRUE_QI_EXPERIENCE);
        var before = progress(trueQi);
        HumanoidTechniqueHost.prepare(trueQi);
        context.assertTrue(progress(trueQi).equals(before), "重复绑定又改了起始等级");
        wandering.discard();
        trueQi.discard();
        context.succeed();
    }

    private static void assertStartingPractice(GameTestHelper context, Vindicator mob, long expected) {
        // 按目录判断哪些式开放练级，期望经验写死成该档门槛，倍率表改了这里不跟着变。
        var registry = TechniqueFabric.service().registry();
        int practiced = 0;
        for (var known : progress(mob).getKnownList()) {
            var definition = registry.find(known.getTechnique()).orElse(null);
            context.assertTrue(definition != null, "目录里没有已学的式");
            long experience = TechniquePractice.experience(known);
            if (TechniquePractice.kind(definition) == TechniquePractice.Kind.NONE) {
                context.assertTrue(experience == 0, "不可练的式也补了经验：" + known.getTechnique().getId());
                continue;
            }
            practiced++;
            context.assertTrue(experience == expected,
                    "起始经验错误：" + known.getTechnique().getId() + " 实际 " + experience + " 应为 " + expected);
        }
        context.assertTrue(practiced > 0, "没有可练的式，起始等级没验到");
    }

    private static UUID sample(LowerVolume wanted) {
        // 在随机 UUID 里找一个下卷分配结果符合要求的；表按 UUID 确定性分桶。
        String lower = PREFIX + "lower";
        String entityId = HumanoidSpecies.VINDICATOR.entityId();
        var volumes = HumanoidBrain.config().volumes();
        return Stream.generate(UUID::randomUUID)
                .limit(VOLUME_SAMPLE_LIMIT)
                .filter(id -> volumes.volumes(entityId, HumanoidTier.TRUE_QI, id).contains(lower)
                        == (wanted == LowerVolume.GRANTED))
                .findFirst()
                .orElseThrow(() -> new AssertionError("学卷表找不到下卷分配为 " + wanted + " 的 UUID"));
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void inspectReportsBothHandsAndBodyIdentity(GameTestHelper context) {
        // 字节入口直接检查当前两手物品与唯一身体 ID，不允许另建功法身体。
        Vindicator mob = prepared(context);
        mob.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.WOODEN_SWORD));
        var request = TechniqueHostRequest.newBuilder()
                .setRequestId(UUID.randomUUID().toString())
                .setEntityUuid(mob.getStringUUID())
                .setInspect(true /* inspect */)
                .build();
        var response = TechniqueProtocol.decodeHostResponse(new HumanoidTechniqueHost()
                .exchange(TechniqueProtocol.encodeHost(request)));
        context.assertTrue(response.getBody().getId().equals(snapshot(mob).getId()), "宿主返回另一具身体");
        context.assertTrue(response.getHeldItems().getMainHand().getItemId().equals("minecraft:iron_axe"),
                "主手持物未读取实际实体");
        context.assertTrue(response.getHeldItems().getOffHand().getItemId().equals("minecraft:wooden_sword"),
                "副手持物未读取实际实体");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void towardTargetImpulseKeepsHorizontalSpeedAcrossElevationAndReplay(GameTestHelper context) {
        // 限速施放中仍获得足额水平冲量，保留跳跃分量且重试不覆盖之后的速度。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        double originalSpeed = mob.getAttributeValue(Attributes.MOVEMENT_SPEED);
        start(context, mob, "knock", target);
        assertMovementSpeed(context, mob, originalSpeed * MOB_CAST_ATTRIBUTE);
        var effects = HumanoidTechniqueHost.prepare(mob).effects();
        target.setPos(mob.position().add(0, 0, TARGET_HORIZONTAL_OFFSET));
        mob.setDeltaMovement(0, VERTICAL_VELOCITY, 0);
        effects.submit(impulse(target));
        Vec3 expected = new Vec3(0, VERTICAL_VELOCITY, IMPULSE_PER_TICK);
        context.assertTrue(mob.getDeltaMovement().distanceTo(expected) < EPSILON, "同高目标冲量方向或速度错误");
        target.setPos(mob.position().add(0, HIGH_TARGET_OFFSET, TARGET_HORIZONTAL_OFFSET));
        mob.setDeltaMovement(0, VERTICAL_VELOCITY, 0);
        var raised = impulse(target);
        effects.submit(raised);
        context.assertTrue(mob.getDeltaMovement().distanceTo(expected) < EPSILON, "错层目标削弱了水平冲量");
        mob.setDeltaMovement(Vec3.ZERO);
        effects.submit(raised);
        context.assertTrue(mob.getDeltaMovement().equals(Vec3.ZERO), "重复冲量请求覆盖了之后的实体速度");
        HumanoidTechniqueHost.removed(mob);
        assertMovementSpeed(context, mob, originalSpeed);
        context.succeed();
    }

    @GameTest(maxTicks = REGION_TIMEOUT, environment = TECHNIQUE_BATCH)
    public void qiSpentOnACastReturnsToTheRegion(GameTestHelper context) {
        // 真起一式要花元的：花掉的在下一个区域窗口原数进所在区域。放到没有别的用例的远处看，那片区域的数才干净。
        var level = context.getLevel();
        var at = new BlockPos(REGION_FAR, context.absolutePos(BlockPos.ZERO).getY(), REGION_FAR);
        level.setChunkForced(at.getX() >> 4, at.getZ() >> 4, true);
        context.startSequence().thenWaitUntil(() -> context.assertTrue(level.isPositionEntityTicking(at)
                && level.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.containing(at).pack()), "远处的区块还没加载"))
                .thenExecute(() -> {
            Vindicator mob = prepared(context);
            LivingEntity target = target(context);
            mob.setNoGravity(true /* noGravity */);
            double stored = body(mob).totalQi();
            String used = castCostingQi(mob, target);
            double spent = stored - body(mob).totalQi();
            context.assertTrue(used != null && spent > EPSILON, "没有一式起得了手又花元：" + used + " 花 " + spent);
            mob.setPos(Vec3.atBottomCenterOf(at));
            double before = regionQi(mob);
            LOGGER.info("出招耗元：{} 花 {}，区域 {}", used, spent, before);
            context.succeedWhen(() -> {
                double gained = regionQi(mob) - before;
                context.assertTrue(gained >= spent - RETURN_TOLERANCE, "花掉的元没回区域：" + used + " 花 " + spent
                        + "，区域多了 " + gained);
                mob.discard();
            });
        });
    }

    private static String castCostingQi(Vindicator mob, LivingEntity target) {
        // 从它会的式里找一个起手就花元的；哪一式花元由目录定，用例不写死。
        var registry = TechniqueFabric.service().registry();
        for (var known : progress(mob).getKnownList()) {
            var definition = registry.find(known.getTechnique()).orElse(null);
            if (definition == null || definition.getCost().getQiCount() == 0) {
                continue;
            }
            double before = body(mob).totalQi();
            var outcome = TechniqueFabric.service().cast(mob.getUUID(), CastRequest.newBuilder()
                    .setBodyId(snapshot(mob).getId())
                    .setTechnique(known.getTechnique())
                    .setTargetId(target.getStringUUID())
                    .setCastId(UUID.randomUUID().toString())
                    .build());
            if (outcome.getPhase() == CastPhase.WARMUP && body(mob).totalQi() < before) {
                return known.getTechnique().getId();
            }
        }
        return null;
    }

    private static double regionQi(LivingEntity mob) {
        return HumanoidFabric.region(mob).inventory().entries().stream().mapToDouble(entry -> entry.amount()).sum();
    }

    private static TechniqueHost.EffectSubmission impulse(LivingEntity target) {
        // 只替换目标高度，冲量沿用正式协议和宿主执行边界。
        var speed = Quantity.newBuilder().setValue(IMPULSE_SPEED).setUnit(Unit.METERS_PER_SECOND).build();
        var impulse = Impulse.newBuilder().setDirection(ImpulseDirection.TOWARD_TARGET).setSpeed(speed).build();
        String id = UUID.randomUUID().toString();
        var effect = EffectIntent.newBuilder()
                .setCastId(id)
                .setEffectId(id)
                .setTargetId(target.getStringUUID())
                .setImpulse(impulse)
                .build();
        return new TechniqueHost.EffectSubmission(id, effect);
    }

    private static Vindicator prepared(GameTestHelper context) {
        // 真炁身体沿用生成器原始库存，费用兼容必须由正式功法契约保证。
        Vindicator mob = generated(context, HumanoidVariant.TRUE_QI, UUID.randomUUID());
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }

    private static Vindicator generated(GameTestHelper context, HumanoidVariant variant, UUID id) {
        // 固定测试场地并用正式生成器绑定指定境界，避免随机档位漏测。
        Vindicator mob = EntityTypes.VINDICATOR.create(context.getLevel(), EntitySpawnReason.COMMAND);
        floor(context);
        mob.setUUID(id);
        Vec3 position = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(ORIGIN, ORIGIN, ORIGIN)));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        mob.setNoAi(true /* aiDisabled */);
        mob.setOnGround(true /* onGround */);
        mob.setPersistenceRequired();
        mob.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
        context.getLevel().addFreshEntity(mob);
        var region = HumanoidFabric.region(mob);
        var request = new HumanoidBodyGenerator.GenerationRequest(
                HumanoidSpecies.VINDICATOR, variant, id, region.inventory(), HumanoidFabric.now());
        bind(mob, HumanoidFabric.generator().generate(request, context.getLevel().getSeed()));
        return mob;
    }

    private static void floor(GameTestHelper context) {
        // 实际寻路需要连续地面，场地只覆盖本测试附近。
        for (int x = 0; x <= FLOOR_EDGE; x++) {
            for (int z = 0; z <= FLOOR_EDGE; z++) {
                context.setBlock(new BlockPos(x, ORIGIN - 1, z), Blocks.STONE);
            }
        }
    }

    private static LivingEntity target(GameTestHelper context) {
        // 无权威人体的牛保留原版血量，便于观察世界打击而不与敌对 AI 互相伤害。
        Mob target = context.spawn(EntityTypes.COW, ORIGIN, ORIGIN, TARGET_Z);
        target.setNoAi(true /* aiDisabled */);
        target.setNoGravity(true /* noGravity */);
        target.setSilent(true /* silent */);
        target.getAttribute(Attributes.MAX_HEALTH).setBaseValue(TARGET_HEALTH);
        target.setHealth((float) TARGET_HEALTH);
        return target;
    }

    private static void bind(Vindicator mob, BodyMessages.BodySnapshot snapshot) {
        // 从合法快照恢复唯一 Store，测试不直接改运行中的权威状态。
        var saved = new HumanoidBodyState.SavedBody(mob.getUUID(), snapshot.toByteArray(), new byte[0][],
                HumanoidFabric.region(mob).sourceId());
        var body = HumanoidBodyState.restore(mob.getUUID(), saved, HumanoidFabric.now(), HumanoidSpecies.VINDICATOR);
        ((HumanoidEntityAccess) mob).meridian$humanoidBody(body);
    }

    private static BodyMessages.BodySnapshot snapshot(Vindicator mob) {
        // 查询实体已经绑定的唯一权威身体。
        return ((HumanoidEntityAccess) mob).meridian$humanoidBody().snapshot();
    }

    private static BodySnapshot body(Vindicator mob) {
        // 情境选择器读取与功法提交一致的当前身体版本。
        return BodyProtobuf.fromMessage(HumanoidTechniqueHost.prepare(mob).body().snapshot());
    }

    private static TechniqueProgress progress(Vindicator mob) {
        // 不重绑死亡或已卸载实体，直接读取权威快照中的功法进度。
        return TechniqueState.read(BodyProtobuf.fromMessage(snapshot(mob)));
    }

    private static TechniqueReference reference(String name) {
        // 测试引用正式清单身份与版本。
        return TechniqueReference.newBuilder().setId(PREFIX + name).setVersion(1).build();
    }

    private static CastOutcome cast(Vindicator mob, String name, LivingEntity target) {
        // 真实服务负责选手、费用和活动提交，不直接触发世界效果。
        var request = CastRequest.newBuilder()
                .setBodyId(snapshot(mob).getId())
                .setTechnique(reference(name))
                .setTargetId(target.getStringUUID())
                .setCastId(UUID.randomUUID().toString())
                .build();
        return TechniqueFabric.service().cast(mob.getUUID(), request);
    }

    private static void start(GameTestHelper context, Vindicator mob, String name, LivingEntity target) {
        // 起手拒绝必须显示完整业务回执，不能等到伤害断言才隐式失败。
        var outcome = cast(mob, name, target);
        context.assertTrue(outcome.getPhase() == CastPhase.WARMUP, "起手失败：" + outcome);
    }

    private static void selected(GameTestHelper context, Vindicator mob, LivingEntity target, String name) {
        // 直接观察实际世界事实驱动的统一情境评分，取大脑候选里评分最高的一式。
        var selected = HumanoidBrain.topStrike(mob, target, body(mob));
        context.assertTrue(selected.filter(reference(name)::equals).isPresent(),
                "情境未选择 " + name + "：" + selected);
    }

    private static void shortWarmup(GameTestHelper context, Vindicator mob, LivingEntity target) {
        // 距离或受伤不应选出长起手的破门、横扫与无承接的万门。
        var selected = HumanoidBrain.topStrike(mob, target, body(mob));
        context.assertTrue(selected.isPresent(), "压力情境没有可用短起手");
        Set<String> longMoves = Set.of(PREFIX + "cleave", PREFIX + "sweep", PREFIX + "finale");
        context.assertTrue(!longMoves.contains(selected.get().getId()), "压力情境仍选择长起手：" + selected);
    }

    private static void doorCast(GameTestHelper context, DoorRule rule) {
        // 两种规则位于独立测试批次，打击前设置并在断言后恢复世界规则。
        Vindicator mob = prepared(context);
        LivingEntity target = target(context);
        BlockPos lower = new BlockPos(ORIGIN, ORIGIN, ORIGIN + 1);
        var state = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.SOUTH);
        context.setBlock(lower, state.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER));
        context.setBlock(lower.above(), state.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
        start(context, mob, "cleave", target);
        var world = context.getLevel();
        var rules = world.getGameRules();
        context.runAfterDelay(CLEAVE_HIT_TICKS - 1, () -> {
            boolean previous = rules.get(GameRules.MOB_GRIEFING);
            rules.set(GameRules.MOB_GRIEFING, rule == DoorRule.ALLOW, world.getServer());
            context.runAfterDelay(DECISION_TICKS, () -> {
                try {
                    boolean remains = world.getBlockState(context.absolutePos(lower)).is(Blocks.OAK_DOOR);
                    context.assertTrue(remains == (rule == DoorRule.DENY), "劈门未遵守 mob_griefing：" + rule);
                    context.assertTrue(mob.getMainHandItem().getDamageValue() == 0, "生物劈门磨损铁斧");
                    context.succeed();
                } finally {
                    rules.set(GameRules.MOB_GRIEFING, previous, world.getServer());
                }
            });
        });
    }

    private static BodyMessages.BodySnapshot exhaustedBody(BodyMessages.BodySnapshot body) {
        // 两臂同时施加短期恒定能力下降，结束时间由真实世界身体时钟推进。
        var result = body.toBuilder();
        var start = BodyMessages.CurvePoint.newBuilder().setOffsetMillis(0).setValue(1).build();
        var end = BodyMessages.CurvePoint.newBuilder().setOffsetMillis(EXHAUSTION_MILLIS).setValue(1).build();
        for (var tissue : body.getStructure().getTissuesList()) {
            if (!tissue.getTagsList().contains("human:arm_muscle")) {
                continue;
            }
            var modifier = BodyMessages.CapabilityModifier.newBuilder()
                    .setId("gametest:exhaustion/" + tissue.getId().replace(':', '/'))
                    .setSource("gametest:exhaustion")
                    .setTissueId(tissue.getId())
                    .setStartMillis(body.getSettledAt().getElapsedMillis())
                    .setStrengthPeak(EXHAUSTED_RATIO)
                    .setBurstPeak(EXHAUSTED_RATIO)
                    .setEndurancePeak(1)
                    .setRecoveryPeak(1)
                    .addCurve(start)
                    .addCurve(end)
                    .build();
            result.addModifiers(modifier);
        }
        return result.build();
    }

    private enum DoorRule { ALLOW, DENY }

    /** 学卷用例要找的下卷分配结果。 */
    private enum LowerVolume { GRANTED, WITHHELD }
}
