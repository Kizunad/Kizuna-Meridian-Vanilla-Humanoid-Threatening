package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.config.TomlFile;
import dev.kizuna.meridian.human.server.HumanContent;
import java.util.Objects;
import org.tomlj.TomlTable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 物种表读取与登记：其他模组在初始化时交来一份 TOML，全部条目校验通过后才逐一登记。 */
public final class HumanoidSpeciesDefinitions {
    private static final TomlFile TOML =
            new TomlFile(HumanoidErrors.SPECIES);
    private static final Set<String> ENTRY_KEYS = Set.of("template", "default_tier", "death_rule", "brain", "living",
            "profile");

    private HumanoidSpeciesDefinitions() {
        // 读取器不持有物种状态，登记结果保存在 HumanoidSpecies。
    }

    public static List<HumanoidSpecies> registerAll(String text) {
        return registerAll(text, SpeciesBodyRules.DEFAULT);
    }

    public static synchronized List<HumanoidSpecies> registerAll(String text, SpeciesBodyRules rules) {
        // 先核对全表，任一条失败时不登记任何物种。
        return register(parse(text), rules);
    }

    static synchronized HumanoidSpecies register(HumanoidSpeciesDefinition definition) {
        return register(List.of(definition), SpeciesBodyRules.DEFAULT).getFirst();
    }

    private static List<HumanoidSpecies> register(List<HumanoidSpeciesDefinition> definitions, SpeciesBodyRules rules) {
        Objects.requireNonNull(rules, "rules");
        for (HumanoidSpeciesDefinition definition : definitions) {
            if (!HumanContent.TEMPLATE_ID.equals(definition.template()) && rules.birth() == null) {
                throw TOML.invalid(HumanoidErrors.TEMPLATE + " " + definition.template());
            }
            if (HumanoidSpecies.fromEntityId(definition.entityId()).isPresent()) {
                throw TOML.invalid("物种已存在 " + definition.entityId());
            }
        }
        return definitions.stream().map(definition -> HumanoidSpecies.register(definition, rules)).toList();
    }

    public static List<HumanoidSpeciesDefinition> parse(String text) {
        // 顶层只有 species 表，每个键是一个实体 ID。
        var parsed = TOML.parse(text);
        TOML.checkKeys(parsed, Set.of("species"), "");
        TomlTable species = TOML.table(parsed, "species", "species");
        var definitions = new ArrayList<HumanoidSpeciesDefinition>();
        for (String entityId : species.keySet()) {
            String path = "species." + entityId;
            definitions.add(definition(entityId, TOML.table(species, entityId, path), path));
        }
        return List.copyOf(definitions);
    }

    private static HumanoidSpeciesDefinition definition(String entityId, TomlTable table, String path) {
        // 模板、默认档位与画像必填；死亡规则缺省为人体规则，大脑缺省接管。
        TOML.checkKeys(table, ENTRY_KEYS, path + ".");
        String template = string(table, "template", path);
        HumanoidTier tier = HumanoidTier.fromId(string(table, "default_tier", path))
                .orElseThrow(() -> TOML.invalid(path + ".default_tier 必须是 mortal、wandering_qi 或 true_qi"));
        var profile = HumanoidConfigLoader.speciesProfile(TOML, TOML.table(table, "profile", path + ".profile"),
                path + ".profile");
        var control = new HumanoidSpeciesDefinition.Control(deathRule(table, path), brain(table, path),
                standing(table, path));
        return new HumanoidSpeciesDefinition(entityId, template, tier, profile, control);
    }

    private static HumanoidDeathRule deathRule(TomlTable table, String path) {
        // 未写时按人体规则判死。
        if (!table.contains("death_rule")) {
            return HumanoidDeathRule.HUMAN;
        }
        return HumanoidDeathRule.fromId(string(table, "death_rule", path))
                .orElseThrow(() -> TOML.invalid(path + ".death_rule 必须是 human 或 never"));
    }

    private static HumanoidSpeciesDefinition.Brain brain(TomlTable table, String path) {
        // 未写时由类人大脑接管；写了就必须是布尔值。
        if (!table.contains("brain")) {
            return HumanoidSpeciesDefinition.Brain.MANAGED;
        }
        if (!(table.get(List.of("brain")) instanceof Boolean managed)) {
            throw TOML.invalid(path + ".brain 必须是布尔值");
        }
        if (managed) {
            return HumanoidSpeciesDefinition.Brain.MANAGED;
        }
        return HumanoidSpeciesDefinition.Brain.UNMANAGED;
    }

    private static HumanoidSpeciesDefinition.Standing standing(TomlTable table, String path) {
        // 未写时算生人；写了就必须是布尔值。
        if (!table.contains("living")) {
            return HumanoidSpeciesDefinition.Standing.LIVING;
        }
        if (!(table.get(List.of("living")) instanceof Boolean living)) {
            throw TOML.invalid(path + ".living 必须是布尔值");
        }
        return living ? HumanoidSpeciesDefinition.Standing.LIVING : HumanoidSpeciesDefinition.Standing.NOT_LIVING;
    }

    private static String string(TomlTable table, String key, String path) {
        // 字符串字段缺失或类型不符都在加载时拒绝。
        if (!(table.get(List.of(key)) instanceof String value)) {
            throw TOML.invalid(path + "." + key + " 必须是字符串");
        }
        return value;
    }
}
