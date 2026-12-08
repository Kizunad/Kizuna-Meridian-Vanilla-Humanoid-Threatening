package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.protocol.pb.BodyMessages.MeridianOpeningStage;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.Vec3;

/** 职守的公开入口：任职时两臂训练成长到位、只升不降，凡人不动；两臂两腿按给定值抬不分档位；「不退」的标签随实体存读。 */
public final class HumanoidDutyGameTest {
    private static final int TIMEOUT = 100;
    private static final BlockPos POS = new BlockPos(2, 2, 2);
    private static final double WANDERING_GROWTH = 0.2;
    private static final double TRUE_QI_GROWTH = 0.35;
    private static final double LOWER_GROWTH = 0.05;
    private static final double ARM_GROWTH = 0.3;
    private static final double LEG_GROWTH = 0.12;
    private static final double BEYOND_ANY_LIMIT = 10;
    private static final double UNTRAINED = 0;
    private static final double EPSILON = 1e-9;
    private static final String HAND_MERIDIAN = "human:hand_meridian";
    private static final String FOOT_MERIDIAN = "human:foot_meridian";
    private static final int BIRTH_ATTEMPTS = 60;

    @GameTest(maxTicks = TIMEOUT)
    public void trainedArmsReachTheGivenGrowthAndOnlyGoUp(GameTestHelper context) {
        // 游炁、真炁各按自己的数抬两臂肌肉的训练成长（不超过各块肌肉的上限），腿不动；再给更低的数不会降；凡人不动。
        for (HumanoidTier tier : HumanoidTier.values()) {
            Villager villager = villager(context, tier);
            List<BodyMessages.TissueState> before = body(villager).getTissueStatesList();
            context.assertTrue(HumanoidDuties.trainArms(villager, WANDERING_GROWTH, TRUE_QI_GROWTH), "任职没成：" + tier);
            double expected = switch (tier) {
                case MORTAL -> 0;
                case WANDERING_QI -> WANDERING_GROWTH;
                case TRUE_QI -> TRUE_QI_GROWTH;
            };
            verify(context, villager, before, expected, tier.id());
            HumanoidDuties.trainArms(villager, LOWER_GROWTH, LOWER_GROWTH);
            verify(context, villager, before, expected, tier.id() + "（再给更低的数）");
            villager.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void trainedLimbsRaiseArmsAndLegsForEveryTier(GameTestHelper context) {
        // 两臂、两腿各按自己的数抬，凡人也抬；再给更低的数不降；给一个大过任何上限的数，每块停在自己的上限。
        for (HumanoidTier tier : HumanoidTier.values()) {
            Villager villager = villager(context, tier);
            List<BodyMessages.TissueState> before = body(villager).getTissueStatesList();
            context.assertTrue(HumanoidDuties.trainLimbs(villager, ARM_GROWTH, LEG_GROWTH), "没抬成：" + tier);
            verify(context, villager, before, ARM_GROWTH, LEG_GROWTH, tier.id());
            HumanoidDuties.trainLimbs(villager, LOWER_GROWTH, LOWER_GROWTH);
            verify(context, villager, before, ARM_GROWTH, LEG_GROWTH, tier.id() + "（再给更低的数）");
            HumanoidDuties.trainLimbs(villager, BEYOND_ANY_LIMIT, BEYOND_ANY_LIMIT);
            verify(context, villager, before, BEYOND_ANY_LIMIT, BEYOND_ANY_LIMIT, tier.id() + "（给到上限以外）");
            villager.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void trainLimbsReachesAClaimedBodyThatIsNotALivingHumanoid(GameTestHelper context) {
        // 测试物种表里的猪 living = false：查不到职守档位，但物种表认领了它、有身体，hasBody 为真，两臂两腿照抬；
        // 没带认领标签的猪没有身体，两个入口都返回 false。剧情里大脑不接管的剑客走的是同一个判定。
        var claimed = context.spawn(EntityTypes.PIG, POS);
        claimed.addTag(SpeciesHookFixture.CLAIM);
        HumanoidSpeciesBirths.birth(claimed, HumanoidTier.MORTAL);
        var stray = context.spawn(EntityTypes.PIG, POS);
        context.assertTrue(HumanoidTiers.of(claimed).isEmpty(), "不算生人的物种查得到职守档位，用例什么都没验");
        context.assertTrue(HumanoidDuties.hasBody(claimed), "认领了的个体却说没有身体");
        context.assertTrue(HumanoidDuties.trainLimbs(claimed, ARM_GROWTH, LEG_GROWTH), "认领了的个体没抬成");
        context.assertTrue(!HumanoidDuties.hasBody(stray), "没认领的个体却说有身体");
        context.assertTrue(!HumanoidDuties.trainLimbs(stray, ARM_GROWTH, LEG_GROWTH), "没认领的个体却抬成了");
        claimed.discard();
        stray.discard();
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void aBodyTheWorldCannotFindYetIsUnreadableAndNothingIsThrown(GameTestHelper context) {
        // 真炁村民必学三卷，学卷要经功法库按 UUID 在世界里找它：还没加进世界时找不到，
        // hasBody、trainLimbs 都返回 false、不往外抛（原来会抛「实体没有功法宿主」，在服务器 tick 里就是崩服）；
        // 加进世界以后再问就有了，照抬。剧情里在出了视距的区块到场的人物走的是同一处。
        Villager villager = unplaced(context, HumanoidTier.TRUE_QI);
        context.assertTrue(!HumanoidDuties.hasBody(villager), "世界里还找不到的个体却说有身体");
        context.assertTrue(!HumanoidDuties.trainLimbs(villager, ARM_GROWTH, LEG_GROWTH), "世界里还找不到的个体却抬成了");
        context.assertTrue(context.getLevel().addFreshEntity(villager), "村民未加入世界");
        context.assertTrue(HumanoidDuties.hasBody(villager), "加进世界以后还说没有身体");
        List<BodyMessages.TissueState> before = body(villager).getTissueStatesList();
        context.assertTrue(HumanoidDuties.trainLimbs(villager, ARM_GROWTH, LEG_GROWTH), "加进世界以后没抬成");
        verify(context, villager, before, ARM_GROWTH, LEG_GROWTH, "加进世界以后");
        villager.discard();
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void tierOfABodyTheTechniqueLibraryCannotFindIsEmptyAndNothingIsThrown(GameTestHelper context) {
        // 职守档位和 hasBody 是同一个判定：功法库找不到的个体查档位为空、不往外抛，靠档位的 trainArms、ensureOpened 也返回 false。
        // 两种找不到各验一次：还没加进世界的（原来会抛「实体没有功法宿主」）；加进了世界、正文还在读的。读完以后照常查得到、抬得动。
        Villager villager = unplaced(context, HumanoidTier.TRUE_QI);
        unreadable(context, villager, "还没加进世界");
        context.assertTrue(context.getLevel().addFreshEntity(villager), "村民未加入世界");
        var access = (HumanoidEntityAccess) villager;
        access.meridian$beginHumanoidLoading();
        unreadable(context, villager, "正文还在读");
        access.meridian$finishHumanoidLoading();
        context.assertTrue(HumanoidTiers.of(villager).equals(Optional.of(HumanoidTier.TRUE_QI)),
                "读完以后查到的档位是 " + HumanoidTiers.of(villager));
        List<BodyMessages.TissueState> before = body(villager).getTissueStatesList();
        context.assertTrue(HumanoidDuties.trainArms(villager, WANDERING_GROWTH, TRUE_QI_GROWTH), "读完以后任职没成");
        verify(context, villager, before, TRUE_QI_GROWTH, "读完以后");
        villager.discard();
        context.succeed();
    }

    private static void unreadable(GameTestHelper context, Villager villager, String when) {
        // 查不到档位，两个靠档位的入口都说这一刻读不到；三样都不抛。
        context.assertTrue(HumanoidTiers.of(villager).isEmpty(), when + "的个体查到了档位：" + HumanoidTiers.of(villager));
        context.assertTrue(!HumanoidDuties.trainArms(villager, WANDERING_GROWTH, TRUE_QI_GROWTH), when + "的个体却任职成了");
        context.assertTrue(!HumanoidDuties.ensureOpened(villager, HAND_MERIDIAN), when + "的个体却保底开了脉");
    }

    @GameTest(maxTicks = TIMEOUT)
    public void standGroundAndTrainedArmsSurviveSaveAndLoad(GameTestHelper context) {
        // 「不退」记成记分板标签、两臂成长记在身体里：实体经原版存读档入口往返一轮，两样都还在；撤掉以后就没有了。
        Villager villager = villager(context, HumanoidTier.WANDERING_QI);
        List<BodyMessages.TissueState> before = body(villager).getTissueStatesList();
        context.assertTrue(!HumanoidDuties.standsGround(villager), "没挂过就带着不退");
        HumanoidDuties.standGround(villager, true);
        HumanoidDuties.trainArms(villager, WANDERING_GROWTH, TRUE_QI_GROWTH);
        var saved = HumanoidEntityNbt.save(villager);
        villager.discard();
        Villager reloaded = EntityTypes.VILLAGER.create(context.getLevel(), EntitySpawnReason.LOAD);
        HumanoidEntityNbt.load(reloaded, saved);
        reloaded.setNoAi(true /* aiDisabled */);
        context.assertTrue(context.getLevel().addFreshEntity(reloaded), "读回来的村民未加入世界");
        context.assertTrue(HumanoidDuties.standsGround(reloaded), "存读一轮以后不退的标签没了");
        verify(context, reloaded, before, WANDERING_GROWTH, "存读一轮以后");
        HumanoidDuties.standGround(reloaded, false);
        context.assertTrue(!HumanoidDuties.standsGround(reloaded), "撤掉以后还在");
        reloaded.discard();
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void ensureOpenedOpensOneHandMeridianOnlyWhenNoneIsOpen(GameTestHelper context) {
        // 一条手经都没开的游炁村民：保底开一条（按构型里的先后是第一条），内腔体积照出生时开脉的扩容量加，
        // 别的经脉不动；再调一次不再开。本来就开着手经的村民不动。凡人不动。
        Villager closed = villager(context, HumanoidTier.WANDERING_QI, false /* handOpened */);
        Villager opened = villager(context, HumanoidTier.WANDERING_QI, true /* handOpened */);
        Villager mortal = villager(context, HumanoidTier.MORTAL);
        BodyMessages.BodySnapshot before = body(closed);
        BodyMessages.BodySnapshot openedBefore = body(opened);
        BodyMessages.BodySnapshot mortalBefore = body(mortal);
        for (Villager villager : List.of(closed, opened, mortal)) {
            context.assertTrue(HumanoidDuties.ensureOpened(villager, HAND_MERIDIAN), "保底开脉没成");
            context.assertTrue(HumanoidDuties.ensureOpened(villager, HAND_MERIDIAN), "再调一次没成");
        }
        BodyMessages.BodySnapshot after = body(closed);
        int first = firstHand(after);
        double gain = HumanoidFabric.config().openedLumenGain();
        for (int index = 0; index < after.getMeridianStatesCount(); index++) {
            boolean target = index == first;
            context.assertTrue(target == (opening(after, index) == MeridianOpeningStage.OPENED
                    && opening(before, index) != MeridianOpeningStage.OPENED), "开的不是第一条手经，或多开了：第 " + index + " 条");
            double grown = after.getStructure().getMeridians(index).getLumenVolume()
                    - before.getStructure().getMeridians(index).getLumenVolume();
            context.assertTrue(Math.abs(grown - (target ? gain : 0)) < EPSILON, "第 " + index + " 条的内腔体积变了 " + grown);
        }
        context.assertTrue(opened(body(opened)).equals(opened(openedBefore)), "本来开着手经的村民被多开了");
        context.assertTrue(opened(body(mortal)).equals(opened(mortalBefore)), "凡人被开了脉");
        List.of(closed, opened, mortal).forEach(Villager::discard);
        context.succeed();
    }

    private static MeridianOpeningStage opening(BodyMessages.BodySnapshot body, int index) {
        return body.getMeridianStates(index).getOpening().getStage();
    }

    private static List<Integer> opened(BodyMessages.BodySnapshot body) {
        // 哪几条经脉是开着的。
        return java.util.stream.IntStream.range(0, body.getMeridianStatesCount())
                .filter(index -> opening(body, index) == MeridianOpeningStage.OPENED).boxed().toList();
    }

    private static int firstHand(BodyMessages.BodySnapshot body) {
        // 构型里第一条手经的下标。
        for (int index = 0; index < body.getMeridianStatesCount(); index++) {
            if (body.getStructure().getMeridians(index).getTagsList().contains(HAND_MERIDIAN)) {
                return index;
            }
        }
        throw new IllegalStateException("身体里没有手经");
    }

    private static boolean handOpened(BodyMessages.BodySnapshot body) {
        return opened(body).stream()
                .anyMatch(index -> body.getStructure().getMeridians(index).getTagsList().contains(HAND_MERIDIAN));
    }

    private static Villager villager(GameTestHelper context, HumanoidTier tier, boolean handOpened) {
        // 出生的身体是抽的，抽到什么和所在区域有关，不能指望一定抽得到「一条手经都没开」的。
        // 要没开手经的：拿凡人的身体先开一条足经，它就是一个游炁、手经一条没开的村民。要开着手经的：抽，不合的丢掉重出。
        if (!handOpened) {
            Villager villager = villager(context, HumanoidTier.MORTAL);
            HumanoidTechniqueHost.prepare(villager).body().openOne(FOOT_MERIDIAN,
                    HumanoidFabric.config().openedLumenGain());
            return villager;
        }
        for (int attempt = 0; attempt < BIRTH_ATTEMPTS; attempt++) {
            Villager villager = villager(context, tier);
            if (handOpened(body(villager))) {
                return villager;
            }
            villager.discard();
        }
        throw new IllegalStateException("连出 " + BIRTH_ATTEMPTS + " 个村民都没有开着的手经");
    }

    private static void verify(GameTestHelper context, Villager villager, List<BodyMessages.TissueState> before,
                               double growth, String where) {
        // 只抬两臂的入口：腿和别的组织一律没变。
        verify(context, villager, before, growth, UNTRAINED, where);
    }

    private static void verify(GameTestHelper context, Villager villager, List<BodyMessages.TissueState> before,
                               double armGrowth, double legGrowth, String where) {
        // 两臂、两腿肌肉：声明了训练的每一块都是「给定值和上限里小的那个」，且不低于原值；别的组织一律没变。
        BodyMessages.BodySnapshot body = body(villager);
        int arms = 0;
        int legs = 0;
        for (int index = 0; index < body.getTissueStatesCount(); index++) {
            BodyMessages.TissueDefinition definition = body.getStructure().getTissues(index);
            BodyMessages.TissueState state = body.getTissueStates(index);
            boolean arm = definition.getTagsList().contains(HumanoidFighters.ARM_MUSCLE) && definition.hasTraining();
            boolean leg = definition.getTagsList().contains(HumanoidFighters.LEG_MUSCLE) && definition.hasTraining();
            double was = before.get(index).getTrainingGrowth();
            double given = UNTRAINED;
            if (arm) {
                given = armGrowth;
            } else if (leg) {
                given = legGrowth;
            }
            double expected = Math.max(was, Math.min(given, definition.getTraining().getMaximumGrowth()));
            context.assertTrue(Math.abs(state.getTrainingGrowth() - expected) < EPSILON, where + " 的 "
                    + definition.getId() + " 训练成长是 " + state.getTrainingGrowth() + "，应当是 " + expected);
            arms += arm ? 1 : 0;
            legs += leg ? 1 : 0;
        }
        context.assertTrue(arms > 0, "身体里没有带训练定义的两臂肌肉，这条用例什么都没验");
        context.assertTrue(legGrowth == UNTRAINED || legs > 0, "身体里没有带训练定义的两腿肌肉，这条用例什么都没验");
    }

    private static BodyMessages.BodySnapshot body(Villager villager) {
        return HumanoidTechniqueHost.prepare(villager).body().snapshot();
    }

    private static Villager villager(GameTestHelper context, HumanoidTier tier) {
        // 指定档位出生、不开 AI，加入世界以后才能走正式的准备流程。
        Villager villager = unplaced(context, tier);
        context.assertTrue(context.getLevel().addFreshEntity(villager), "村民未加入世界");
        return villager;
    }

    private static Villager unplaced(GameTestHelper context, HumanoidTier tier) {
        // 指定档位出生、不开 AI，还没加进世界：功法库这时按 UUID 找不到它。
        Villager villager = EntityTypes.VILLAGER.create(context.getLevel(), EntitySpawnReason.COMMAND);
        Vec3 position = Vec3.atBottomCenterOf(context.absolutePos(POS));
        villager.setUUID(UUID.randomUUID());
        villager.snapTo(position.x, position.y, position.z, 0, 0);
        villager.setNoAi(true /* aiDisabled */);
        HumanoidSpeciesBirths.birth(villager, tier);
        return villager;
    }
}
