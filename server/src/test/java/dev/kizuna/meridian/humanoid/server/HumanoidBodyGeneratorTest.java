package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.config.TomlFile;
import dev.kizuna.meridian.human.server.HumanContent;
import dev.kizuna.meridian.human.server.HumanBirth;
import dev.kizuna.meridian.human.server.HumanOpening;
import dev.kizuna.meridian.protocol.QiDensity;
import dev.kizuna.meridian.protocol.pb.AddonMessages;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.protocol.pb.BodyMessages.MeridianOpeningStage;
import dev.kizuna.meridian.qivariants.server.QiVariantRegistry;
import dev.kizuna.meridian.qivariants.server.QiVariantsContent;
import dev.kizuna.meridian.server.AddonRegistry;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

/** 变体边界、容量和可复现性回归。 */
public class HumanoidBodyGeneratorTest {
    private static final int SEED_COUNT = 24;
    private static final int MERIDIAN_COUNT = 36;
    private static final long WORLD_SEED_MULTIPLIER = 17L;
    private static final long WORLD_SEED_OFFSET = 9;
    private static final long REPRODUCIBLE_WORLD_SEED = 987654321L;
    private static final double EXPECTED_LIFESPAN_YEARS = 80.0;
    private static final double TIME_TOLERANCE = 0.0001;
    private static final double PROBABILITY_TOLERANCE = 0.000001;
    private static final double VOLUME_TOLERANCE = 1e-7;
    private static final double WANDERING_TRADER_WANDERING_LEG_GROWTH = 0.20;
    private static final double WANDERING_TRADER_TRUE_LEG_GROWTH = 0.35;
    private static final double NO_LEG_GROWTH = 0;
    private static final String LEG_MUSCLE_TAG = "human:leg_muscle";
    private static final int LEG_MUSCLE_COUNT = 6;
    private static final double FREE_DENSITY = 0.01;
    private static final double LIQUID_DENSITY = 0.1;
    private static final double PILLAGER_WANDERING_ARM_GROWTH = 0.20;
    private static final double PILLAGER_TRUE_ARM_GROWTH = 0.35;
    private static final int ARM_MUSCLE_COUNT = 6;
    private static final String ARM_MUSCLE_TAG = "human:arm_muscle";
    private HumanoidBodyGenerator generator;
    private HumanoidConfig config;

    @Before
    public void setUp() {
        // 测试使用真实 Human/Qi-Variants 内容包和 Framework 注册表，不伪造模板或属性目录。
        AddonMessages.AddonHostProfile host = AddonMessages.AddonHostProfile.newBuilder()
                .setHostId("meridian:java_reference")
                .setApiVersion(1)
                .addCapabilities(AddonRegistry.BODY_TEMPLATES)
                .addCapabilities(AddonRegistry.ORGAN_RECIPES)
                .addCapabilities(AddonRegistry.ORGAN_INTAKE)
                .addCapabilities(AddonRegistry.ACTIONS)
                .addCapabilities(AddonRegistry.TISSUE_RECOVERY)
                .addCapabilities(AddonRegistry.PASSIVE_QI_FLOW)
                .addCapabilities(AddonRegistry.OPENING_DEFINITIONS)
                .addCapabilities(AddonRegistry.OPENING_RUNTIME)
                .addCapabilities(AddonRegistry.ORGAN_ENDURANCE)
                .build();
        AddonMessages.AddonRegistration registration = AddonMessages.AddonRegistration.newBuilder()
                .setProtocolVersion(1)
                .setHost(host)
                .addBundles(HumanContent.bundle())
                .addBundles(QiVariantsContent.bundle())
                .build();
        AddonRegistry installed = AddonRegistry.load(registration);
        QiVariantRegistry variants = QiVariantRegistry.load(installed, QiVariantsContent.catalog());
        config = HumanoidConfigLoader.defaults();
        generator = new HumanoidBodyGenerator(variants, config);
    }

    @Test
    public void everySpeciesAndVariantStaysWithinTheFrameworkSnapshotContract() {
        // 多个随机种子覆盖全部物种和两档，确保开拓、密度和体积约束没有统计性越界。
        double metalAmount = 2.0;
        RegionInventory region = RegionInventory.fromShares(1.0,
                Map.of("meridian:metal", metalAmount, "meridian:wood", 1.0, "qi_variants:withering", 1.0));
        for (HumanoidSpecies species : HumanoidSpecies.values()) {
            for (HumanoidVariant variant : HumanoidVariant.values()) {
                for (int seed = 0; seed < SEED_COUNT; seed++) {
                    UUID id = UUID.nameUUIDFromBytes((species.entityId() + variant + seed).getBytes());
                    var request = new HumanoidBodyGenerator.GenerationRequest(species, variant, id, region, null);
                    long worldSeed = seed * WORLD_SEED_MULTIPLIER + WORLD_SEED_OFFSET;
                    BodyMessages.BodySnapshot body = generator.generate(request, worldSeed);
                    var vitality = body.getVitality();
                    assertEquals(MERIDIAN_COUNT, body.getMeridianStatesCount());
                    assertEquals(EXPECTED_LIFESPAN_YEARS * HumanBirth.SECONDS_PER_YEAR,
                            vitality.getLifespanLimitSeconds(), TIME_TOLERANCE);
                    double ageSeconds = vitality.getAgeSeconds();
                    assertTrue(ageSeconds >= config.minimumAgeYears() * HumanBirth.SECONDS_PER_YEAR);
                    assertTrue(ageSeconds <= config.maximumAgeYears() * HumanBirth.SECONDS_PER_YEAR);
                    verifyMeridians(body, variant);
                }
            }
        }
    }

    @Test
    public void sameWorldSeedAndUuidProduceTheSameSnapshot() {
        // 生成器必须固定随机调用顺序；相同世界种子和实体身份的快照字节应完全相同。
        UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");
        double concentration = 1.2;
        double fireAmount = 4.0;
        double earthAmount = 2.0;
        RegionInventory region = RegionInventory.fromShares(concentration,
                Map.of("meridian:fire", fireAmount, "meridian:earth", earthAmount));
        var request = new HumanoidBodyGenerator.GenerationRequest(
                HumanoidSpecies.EVOKER, HumanoidVariant.TRUE_QI, id, region, null);
        byte[] first = generator.generate(request, REPRODUCIBLE_WORLD_SEED).toByteArray();
        byte[] second = generator.generate(request, REPRODUCIBLE_WORLD_SEED).toByteArray();
        assertArrayEquals(first, second);
    }

    @Test
    public void tiersReadBackFromGeneratedBodies() {
        // 凡人档保持游炁境界但不开任何经脉；三档出生后都能从快照读回；不开脉的出生不接受真炁变体。
        UUID id = UUID.fromString("66666666-7777-8888-9999-000000000000");
        RegionInventory region = RegionInventory.fromShares(1.0, Map.of("meridian:fire", 1.0));
        var wandering = new HumanoidBodyGenerator.GenerationRequest(
                HumanoidSpecies.VILLAGER, HumanoidVariant.WANDERING_QI, id, region, null);
        var trueQi = new HumanoidBodyGenerator.GenerationRequest(
                HumanoidSpecies.VILLAGER, HumanoidVariant.TRUE_QI, id, region, null);
        var random = HumanoidBodyGenerator.randomFor(REPRODUCIBLE_WORLD_SEED, id);
        BodyMessages.BodySnapshot mortal = generator.generateUnopened(wandering, random);
        assertEquals(BodyMessages.Realm.WANDERING_QI, mortal.getRealm());
        assertTrue(mortal.getMeridianStatesList().stream()
                .noneMatch(meridian -> meridian.getOpening().getStage() == MeridianOpeningStage.OPENED));
        assertEquals(HumanoidTier.MORTAL, HumanoidTier.of(mortal));
        assertEquals(HumanoidTier.WANDERING_QI,
                HumanoidTier.of(generator.generate(wandering, REPRODUCIBLE_WORLD_SEED)));
        assertEquals(HumanoidTier.TRUE_QI, HumanoidTier.of(generator.generate(trueQi, REPRODUCIBLE_WORLD_SEED)));
        assertThrows(IllegalArgumentException.class, () -> generator.generateUnopened(trueQi, random));
    }

    @Test
    public void eliteOpensBothRealmsAtTheFillCeiling() {
        // 精锐：游炁、真炁两层十六条全开，开着的经脉内腔、外壁装填和主密度都在上限；游炁不能是精锐。
        UUID id = UUID.nameUUIDFromBytes("elite-evoker".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        RegionInventory region = RegionInventory.fromShares(1.0, Map.of("meridian:fire", 1.0));
        var request = new HumanoidBodyGenerator.GenerationRequest(HumanoidSpecies.EVOKER, HumanoidVariant.TRUE_QI,
                id, region, null);
        BodyMessages.BodySnapshot elite = generator.generateElite(request,
                HumanoidBodyGenerator.randomFor(REPRODUCIBLE_WORLD_SEED, id));
        HumanoidConfig.FillRange fill = config.trueQiFill();
        HumanoidConfig.SpeciesProfile profile = config.profile(HumanoidSpecies.EVOKER);
        int opened = 0;
        for (int index = 0; index < elite.getStructure().getMeridiansCount(); index++) {
            BodyMessages.MeridianDefinition definition = elite.getStructure().getMeridians(index);
            BodyMessages.MeridianState state = elite.getMeridianStates(index);
            BodyMessages.Realm minimum = HumanOpening.minimumRealm(definition.getId());
            boolean lowerRealms = minimum == BodyMessages.Realm.WANDERING_QI || minimum == BodyMessages.Realm.TRUE_QI;
            assertEquals(definition.getId(), lowerRealms,
                    state.getOpening().getStage() == MeridianOpeningStage.OPENED);
            if (!lowerRealms) {
                continue;
            }
            opened++;
            double lumen = Math.min(Math.nextDown(1.0), fill.lumenMaximum() * profile.fillMultiplier());
            double wall = Math.min(Math.nextDown(1.0), fill.wallMaximum() * profile.wallFillMultiplier());
            assertEquals(definition.getLumenVolume() * lumen, QiDensity.volume(state.getLumenQi()), VOLUME_TOLERANCE);
            assertEquals(definition.getWallVolume() * wall, QiDensity.volume(state.getWallQi()), VOLUME_TOLERANCE);
            assertEquals(Math.nextDown(fill.densityMaximum()), state.getLumenQi().getEntries(0).getDensity(), 0);
        }
        assertEquals(16, opened);
        var wandering = new HumanoidBodyGenerator.GenerationRequest(HumanoidSpecies.EVOKER,
                HumanoidVariant.WANDERING_QI, id, region, null);
        assertThrows(IllegalArgumentException.class, () -> generator.generateElite(wandering,
                HumanoidBodyGenerator.randomFor(REPRODUCIBLE_WORLD_SEED, id)));
    }

    @Test
    public void wanderingTraderLegMusclesStartWithConfiguredTrainingGrowth() {
        // 流浪商人的六块腿肌肉按境界获得配置成长，其他组织和物种保持零成长。
        RegionInventory region = RegionInventory.fromShares(1.0, Map.of("meridian:fire", 1.0));
        BodyMessages.BodySnapshot wandering = generateBody(HumanoidSpecies.WANDERING_TRADER,
                HumanoidVariant.WANDERING_QI, region);
        BodyMessages.BodySnapshot trueQi = generateBody(HumanoidSpecies.WANDERING_TRADER,
                HumanoidVariant.TRUE_QI, region);
        BodyMessages.BodySnapshot villager = generateBody(HumanoidSpecies.VILLAGER,
                HumanoidVariant.TRUE_QI, region);
        assertLegGrowth(wandering, WANDERING_TRADER_WANDERING_LEG_GROWTH);
        assertLegGrowth(trueQi, WANDERING_TRADER_TRUE_LEG_GROWTH);
        assertLegGrowth(villager, NO_LEG_GROWTH);
    }

    @Test
    public void onlyPillagerCultivatorsStartWithArmTrainingGrowth() {
        // 掠夺者两档六块臂肌带固定成长；其他物种和凡人臂肌没有成长，所有待巩固负荷为零。
        RegionInventory region = RegionInventory.absent();
        for (HumanoidSpecies species : HumanoidSpecies.values()) {
            for (HumanoidVariant variant : HumanoidVariant.values()) {
                double expected = expectedArmGrowth(species, variant);
                assertArmGrowth(generateBody(species, variant, region), expected);
            }
        }
        UUID id = UUID.nameUUIDFromBytes("mortal-pillager".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var request = new HumanoidBodyGenerator.GenerationRequest(HumanoidSpecies.PILLAGER,
                HumanoidVariant.WANDERING_QI, id, region, null);
        var random = HumanoidBodyGenerator.randomFor(REPRODUCIBLE_WORLD_SEED, id);
        assertArmGrowth(generator.generateUnopened(request, random), 0);
    }

    @Test
    public void armTrainingConfigurationDoesNotChangeOtherBirthSampling() {
        // 关闭手臂成长后，只有六块臂肌的成长字段改变，不消耗或移动身体随机流。
        String defaults = TomlFile.resource(HumanoidBodyGeneratorTest.class, HumanoidConfigLoader.DEFAULT_RESOURCE);
        String disabled = defaults.replace("wandering_qi_arm_training_growth = 0.20",
                        "wandering_qi_arm_training_growth = 0.0")
                .replace("true_qi_arm_training_growth = 0.35", "true_qi_arm_training_growth = 0.0");
        var untrained = new HumanoidBodyGenerator(generatorRegistry(), HumanoidConfigLoader.parse(disabled));
        UUID id = UUID.nameUUIDFromBytes("arm-growth".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (HumanoidVariant variant : HumanoidVariant.values()) {
            var request = new HumanoidBodyGenerator.GenerationRequest(HumanoidSpecies.PILLAGER, variant,
                    id, RegionInventory.absent(), null);
            var trained = generator.generate(request, REPRODUCIBLE_WORLD_SEED).toBuilder();
            for (var tissue : trained.getTissueStatesBuilderList()) {
                tissue.setTrainingGrowth(0);
            }
            assertEquals(untrained.generate(request, REPRODUCIBLE_WORLD_SEED), trained.build());
        }
    }

    @Test
    public void armTrainingConfigurationRejectsInvalidGrowth() {
        // 成长必须是有限的闭区间比例，不能绕过出生配置校验。
        String defaults = TomlFile.resource(HumanoidBodyGeneratorTest.class, HumanoidConfigLoader.DEFAULT_RESOURCE);
        for (String invalid : List.of("-0.1", "1.1", "nan", "inf")) {
            String text = defaults.replace("true_qi_arm_training_growth = 0.35",
                    "true_qi_arm_training_growth = " + invalid);
            assertThrows(IllegalArgumentException.class, () -> HumanoidConfigLoader.parse(text));
        }
    }

    @Test
    public void regionDebtLineDefaultsWhenMissingAndRejectsOutOfRange() {
        // 旧配置文件没有还账线时用随包默认值；写了就必须在 0 到 1 之间。
        String defaults = TomlFile.resource(HumanoidBodyGeneratorTest.class, HumanoidConfigLoader.DEFAULT_RESOURCE);
        String line = "region_debt_min_concentration = 0.5";
        assertTrue(defaults.contains(line));
        assertEquals(HumanoidConfigLoader.DEFAULT_REGION_DEBT_MIN_CONCENTRATION,
                HumanoidConfigLoader.parse(defaults).regionDebtMinConcentration(), 0);
        assertEquals(HumanoidConfigLoader.DEFAULT_REGION_DEBT_MIN_CONCENTRATION,
                HumanoidConfigLoader.parse(defaults.replace(line, "")).regionDebtMinConcentration(), 0);
        assertEquals(0.2, HumanoidConfigLoader.parse(defaults.replace(line, "region_debt_min_concentration = 0.2"))
                .regionDebtMinConcentration(), 0);
        for (String invalid : List.of("-0.1", "1.1", "nan")) {
            String text = defaults.replace(line, "region_debt_min_concentration = " + invalid);
            assertThrows(IllegalArgumentException.class, () -> HumanoidConfigLoader.parse(text));
        }
    }

    private static double expectedArmGrowth(HumanoidSpecies species, HumanoidVariant variant) {
        if (species != HumanoidSpecies.PILLAGER) {
            return 0;
        }
        return variant == HumanoidVariant.TRUE_QI
                ? PILLAGER_TRUE_ARM_GROWTH : PILLAGER_WANDERING_ARM_GROWTH;
    }

    private static void assertArmGrowth(BodyMessages.BodySnapshot body, double expectedGrowth) {
        // 按真实人体标签核对六肌，不依赖模板列表中的固定下标。
        int armCount = 0;
        for (int index = 0; index < body.getStructure().getTissuesCount(); index++) {
            var definition = body.getStructure().getTissues(index);
            var state = body.getTissueStates(index);
            if (definition.getTagsList().contains(ARM_MUSCLE_TAG)) {
                armCount++;
                assertEquals(expectedGrowth, state.getTrainingGrowth(), TIME_TOLERANCE);
            }
            assertEquals(0, state.getPendingTrainingLoad(), TIME_TOLERANCE);
        }
        assertEquals(ARM_MUSCLE_COUNT, armCount);
    }

    @Test
    public void regionInventoryAggregatesPhasesAndFiltersInvalidSources() {
        // 同属性不同相态先合计；无属性和目录外属性不能进入 Qi-Variants 抽取输入。
        double freeMetalAmount = 2;
        double liquidMetalAmount = 3;
        double noAttributeAmount = 20;
        double outsideAmount = 50;
        RegionInventory region = RegionInventory.present(1,
                List.of(new RegionInventory.Entry("meridian:metal", FREE_DENSITY, freeMetalAmount),
                        new RegionInventory.Entry("meridian:metal", LIQUID_DENSITY, liquidMetalAmount),
                        new RegionInventory.Entry("meridian:none", FREE_DENSITY, noAttributeAmount),
                        new RegionInventory.Entry("other:outside", LIQUID_DENSITY, outsideAmount)));
        double expectedMetalAmount = freeMetalAmount + liquidMetalAmount;
        assertEquals(Map.of("meridian:metal", expectedMetalAmount), region.eligibleShares(generatorRegistry()));
    }

    @Test
    public void trueQiProbabilityIsMonotonicAndCapped() {
        // 浓度超过参考值后概率保持封顶，没有区域则使用独立默认因子。
        RegionInventory empty = RegionInventory.present(0, List.of());
        double normalConcentration = 0.5;
        double highConcentration = 2;
        double normalProbability = 0.125;
        double cappedProbability = 0.25;
        RegionInventory normal = RegionInventory.present(normalConcentration, List.of());
        RegionInventory high = RegionInventory.present(highConcentration, List.of());
        assertEquals(0.0, generator.trueQiProbability(HumanoidSpecies.VILLAGER, empty), PROBABILITY_TOLERANCE);
        assertEquals(normalProbability,
                generator.trueQiProbability(HumanoidSpecies.VILLAGER, normal), PROBABILITY_TOLERANCE);
        assertEquals(cappedProbability,
                generator.trueQiProbability(HumanoidSpecies.VILLAGER, high), PROBABILITY_TOLERANCE);
        assertEquals(cappedProbability * config.trueQiNoRegionFactor(),
                generator.trueQiProbability(HumanoidSpecies.VILLAGER, RegionInventory.absent()),
                PROBABILITY_TOLERANCE);
    }

    @Test
    public void malformedConfigurationIsRejected() {
        // 缺失章节不是“使用默认值”，防止运营方误以为配置已生效。
        assertThrows(IllegalArgumentException.class,
                () -> HumanoidConfigLoader.parse("config_version = 1\n"));
    }

    private QiVariantRegistry generatorRegistry() {
        // 从生成器的概率输入无法反向取得注册表；用同一真实内容重新安装供过滤断言使用。
        AddonMessages.AddonHostProfile host = AddonMessages.AddonHostProfile.newBuilder()
                .setHostId("meridian:java_reference")
                .setApiVersion(1)
                .build();
        AddonMessages.AddonRegistration registration = AddonMessages.AddonRegistration.newBuilder()
                .setProtocolVersion(1)
                .setHost(host)
                .addBundles(QiVariantsContent.bundle())
                .build();
        AddonRegistry installed = AddonRegistry.load(registration);
        return QiVariantRegistry.load(installed, QiVariantsContent.catalog());
    }

    private BodyMessages.BodySnapshot generateBody(HumanoidSpecies species, HumanoidVariant variant,
                                                   RegionInventory region) {
        UUID id = UUID.nameUUIDFromBytes((species.entityId() + variant).getBytes());
        var request = new HumanoidBodyGenerator.GenerationRequest(species, variant, id, region, null);
        return generator.generate(request, REPRODUCIBLE_WORLD_SEED);
    }

    private static void assertLegGrowth(BodyMessages.BodySnapshot body, double expectedGrowth) {
        int legCount = 0;
        for (int index = 0; index < body.getStructure().getTissuesCount(); index++) {
            BodyMessages.TissueDefinition definition = body.getStructure().getTissues(index);
            BodyMessages.TissueState state = body.getTissueStates(index);
            boolean legMuscle = definition.getTagsList().contains(LEG_MUSCLE_TAG);
            if (legMuscle) {
                legCount++;
            }
            double expected = legMuscle ? expectedGrowth : NO_LEG_GROWTH;
            assertEquals(expected, state.getTrainingGrowth(), TIME_TOLERANCE);
        }
        assertEquals(LEG_MUSCLE_COUNT, legCount);
    }

    private void verifyMeridians(BodyMessages.BodySnapshot body, HumanoidVariant variant) {
        // 每条状态按当前结构容量校验，真炁层级还必须满足游炁前置全开规则。
        var structure = body.getStructure();
        for (int index = 0; index < structure.getMeridiansCount(); index++) {
            BodyMessages.MeridianDefinition definition = structure.getMeridians(index);
            BodyMessages.MeridianState state = body.getMeridianStates(index);
            assertTrue(QiDensity.volume(state.getLumenQi()) <= definition.getLumenVolume() + VOLUME_TOLERANCE);
            assertTrue(QiDensity.volume(state.getWallQi()) <= definition.getWallVolume() + VOLUME_TOLERANCE);
            BodyMessages.Realm minimum = HumanOpening.minimumRealm(definition.getId());
            var openingStage = state.getOpening().getStage();
            if (variant == HumanoidVariant.WANDERING_QI) {
                assertFalse(minimum == BodyMessages.Realm.TRUE_QI
                        && openingStage == BodyMessages.MeridianOpeningStage.OPENED);
            } else if (minimum == BodyMessages.Realm.WANDERING_QI) {
                assertEquals(BodyMessages.MeridianOpeningStage.OPENED, openingStage);
            }
        }
    }
}
