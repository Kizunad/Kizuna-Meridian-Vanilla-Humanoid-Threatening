package dev.kizuna.meridian.humanoid.server;

import java.util.HashMap;
import java.util.Map;

/** 不可变出生参数；所有数值都可由 TOML 覆盖。 */
public record HumanoidConfig(
        int configVersion,
        double lifespanYears,
        double minimumAgeYears,
        double maximumAgeYears,
        double openedLumenGain,
        double naturalFillVolumeRatio,
        double mainAttributeShareMinimum,
        double mainAttributeShareMaximum,
        double trueQiReferenceConcentration,
        double trueQiConcentrationCap,
        double trueQiNoRegionFactor,
        double regionDebtMinConcentration,
        FillRange wanderingFill,
        FillRange trueQiFill,
        Map<String, SpeciesProfile> speciesProfiles) {

    public HumanoidConfig {
        // 先校验全局范围，防止生成过程中才发现寿命或体积无法表示。
        if (configVersion <= 0 || !finitePositive(lifespanYears)
                || !finiteRange(minimumAgeYears, maximumAgeYears)
                || maximumAgeYears > lifespanYears || openedLumenGain <= 0
                || !fraction(naturalFillVolumeRatio) || !fraction(mainAttributeShareMinimum)
                || !fraction(mainAttributeShareMaximum) || mainAttributeShareMinimum > mainAttributeShareMaximum
                || !finitePositive(trueQiReferenceConcentration) || !fraction(trueQiConcentrationCap)
                || !fraction(trueQiNoRegionFactor) || !fraction(regionDebtMinConcentration)) {
            throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 全局范围无效");
        }
        if (wanderingFill == null || trueQiFill == null) {
            throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 装填范围不能为空");
        }
        var builtIn = HumanoidSpecies.values();
        if (speciesProfiles == null || speciesProfiles.size() != builtIn.size()) {
            throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 必须为七种类人实体提供配置");
        }
        var copiedProfiles = new HashMap<String, SpeciesProfile>();
        for (HumanoidSpecies species : builtIn) {
            SpeciesProfile profile = speciesProfiles.get(species.entityId());
            if (profile == null) {
                throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 缺少 " + species.entityId());
            }
            copiedProfiles.put(species.entityId(), profile);
        }
        speciesProfiles = Map.copyOf(copiedProfiles);
    }

    public SpeciesProfile profile(HumanoidSpecies species) {
        // 内置物种按实体 ID 读本配置；登记物种使用自身定义里的画像。
        if (species == null) {
            throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 物种不能为空");
        }
        return species.definition()
                .map(HumanoidSpeciesDefinition::profile)
                .orElseGet(() -> speciesProfiles.get(species.entityId()));
    }

    private static boolean finitePositive(double value) {
        // 正数参数不能接受无穷或 NaN。
        return Double.isFinite(value) && value > 0;
    }

    private static boolean fraction(double value) {
        // 比例统一限定在闭区间，生成器会对实际密度上界采用左闭右开处理。
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private static boolean finiteRange(double minimum, double maximum) {
        // 年龄范围允许固定值，但不能倒置。
        return Double.isFinite(minimum) && Double.isFinite(maximum) && minimum >= 0 && minimum <= maximum;
    }

    /** 一档变体的经脉装填和密度区间。 */
    public record FillRange(double lumenMinimum, double lumenMaximum,
                            double wallMinimum, double wallMaximum,
                            double densityMinimum, double densityMaximum,
                            double freeResidualProbability, double freeResidualVolumeMaximum) {
        private static final double MINIMUM_DENSITY = 0.01;

        public FillRange {
            // 内腔、外壁使用稳定体积比例；密度上限是开区间端点。
            if (!range(lumenMinimum, lumenMaximum) || !range(wallMinimum, wallMaximum)
                    || !Double.isFinite(densityMinimum) || !Double.isFinite(densityMaximum)
                    || densityMinimum < MINIMUM_DENSITY || densityMinimum >= densityMaximum
                    || !fraction(freeResidualProbability) || !fraction(freeResidualVolumeMaximum)) {
                throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 装填或密度范围无效");
            }
        }

        private static boolean range(double minimum, double maximum) {
            // 装填比例可以为零，但不能超过稳定容量。
            return fraction(minimum) && fraction(maximum) && minimum <= maximum;
        }
    }

    /** 单一物种的偏向参数，只影响抽样分布，不改变模板结构。 */
    public record SpeciesProfile(double trueQiBaseProbability,
                                 double openingCountMultiplier,
                                 double fillMultiplier,
                                 double wallFillMultiplier,
                                 double armOpeningWeight,
                                 double footOpeningWeight,
                                 double wanderingQiLegTrainingGrowth,
                                 double trueQiLegTrainingGrowth,
                                 double wanderingQiArmTrainingGrowth,
                                 double trueQiArmTrainingGrowth) {
        public SpeciesProfile {
            // 权重允许为零但不能为负；成长比例必须在闭区间内。
            if (!fraction(trueQiBaseProbability) || !positive(openingCountMultiplier)
                    || !positive(fillMultiplier) || !positive(wallFillMultiplier)
                    || !nonNegative(armOpeningWeight) || !nonNegative(footOpeningWeight)
                    || !fraction(wanderingQiLegTrainingGrowth) || !fraction(trueQiLegTrainingGrowth)
                    || !fraction(wanderingQiArmTrainingGrowth) || !fraction(trueQiArmTrainingGrowth)) {
                throw HumanoidErrors.invalid(HumanoidErrors.CONFIG + ": 物种偏向范围无效");
            }
        }

        private static boolean fraction(double value) {
            // 物种真炁基础概率是闭区间比例。
            return Double.isFinite(value) && value >= 0 && value <= 1;
        }

        private static boolean positive(double value) {
            // 分布乘数必须保留正的抽样机会。
            return Double.isFinite(value) && value > 0;
        }

        private static boolean nonNegative(double value) {
            // 通路偏向可以关闭某类候选，但不能制造负权重。
            return Double.isFinite(value) && value >= 0;
        }
    }
}
