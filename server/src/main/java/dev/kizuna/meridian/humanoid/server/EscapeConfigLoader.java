package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.config.TomlFile;
import org.tomlj.TomlTable;

import java.nio.file.Path;
import java.util.Set;

/** meridian-humanoid-escape.toml 的读取器：拼错的键、越界的值拒绝启动。 */
public final class EscapeConfigLoader {
    public static final String DEFAULT_RESOURCE = "/meridian-humanoid-escape.toml";
    private static final TomlFile TOML = new TomlFile(HumanoidErrors.CONFIG + " " + DEFAULT_RESOURCE);
    private static final Set<String> ROOT = Set.of("urgency", "stuck", "detour", "dig", "limits");

    private EscapeConfigLoader() {
        // 只有静态入口。
    }

    public static EscapeConfig defaults() {
        return parse(TomlFile.resource(EscapeConfigLoader.class, DEFAULT_RESOURCE));
    }

    public static EscapeConfig load(Path path) {
        // 首次加载导出默认文件；旧文件缺新版的键时按默认补上，解析通过后写回，运营方的值不动。
        return TomlFile.load(path, EscapeConfigLoader.class, DEFAULT_RESOURCE, EscapeConfigLoader::parse);
    }

    public static EscapeConfig parse(String text) {
        TomlTable root = TOML.parse(text);
        TOML.checkKeys(root, ROOT, "");
        TomlTable urgency = TOML.table(root, "urgency", "urgency");
        TOML.checkKeys(urgency, Set.of("recent_hurt_ticks", "check_interval_ticks"), "urgency.");
        TomlTable stuck = TOML.table(root, "stuck", "stuck");
        TOML.checkKeys(stuck, Set.of("distance", "checks", "cache_ticks", "close_enough"), "stuck.");
        TomlTable detour = TOML.table(root, "detour", "detour");
        TOML.checkKeys(detour, Set.of("angle_degrees", "distance"), "detour.");
        TomlTable dig = TOML.table(root, "dig", "dig");
        TOML.checkKeys(dig, Set.of("max_probe_blocks", "max_blocks_per_column", "watts_per_hardness",
                "swing_ticks", "tool_multiplier", "breach_to_target", "breach_max_rise"), "dig.");
        TomlTable limits = TOML.table(root, "limits", "limits");
        TOML.checkKeys(limits, Set.of("per_mob_cooldown_ticks", "global_budget_per_tick"), "limits.");
        return new EscapeConfig(
                TOML.positiveInteger(urgency, "recent_hurt_ticks", "urgency.recent_hurt_ticks"),
                TOML.positiveInteger(urgency, "check_interval_ticks", "urgency.check_interval_ticks"),
                TOML.finiteNumber(stuck, "distance", "stuck.distance"),
                TOML.positiveInteger(stuck, "checks", "stuck.checks"),
                TOML.positiveInteger(stuck, "cache_ticks", "stuck.cache_ticks"),
                TOML.finiteNumber(stuck, "close_enough", "stuck.close_enough"),
                TOML.finiteNumber(detour, "angle_degrees", "detour.angle_degrees"),
                TOML.finiteNumber(detour, "distance", "detour.distance"),
                TOML.positiveInteger(dig, "max_probe_blocks", "dig.max_probe_blocks"),
                TOML.positiveInteger(dig, "max_blocks_per_column", "dig.max_blocks_per_column"),
                TOML.finiteNumber(dig, "watts_per_hardness", "dig.watts_per_hardness"),
                TOML.positiveInteger(dig, "swing_ticks", "dig.swing_ticks"),
                TOML.finiteNumber(dig, "tool_multiplier", "dig.tool_multiplier"),
                bool(dig, "breach_to_target"),
                TOML.finiteNumber(dig, "breach_max_rise", "dig.breach_max_rise"),
                integer(limits, "per_mob_cooldown_ticks"),
                integer(limits, "global_budget_per_tick"));
    }

    private static boolean bool(TomlTable table, String key) {
        Boolean value = table.isBoolean(key) ? table.getBoolean(key) : null;
        if (value == null) {
            throw TOML.invalid("dig." + key + " 必须是 true 或 false");
        }
        return value;
    }

    private static int integer(TomlTable table, String key) {
        // 允许 0（关掉冷却、或全服预算 0 = 一块都不拆）。
        Long value = table.isLong(key) ? table.getLong(key) : null;
        if (value == null || value < 0 || value > Integer.MAX_VALUE) {
            throw TOML.invalid("limits." + key + " 必须是非负整数");
        }
        return value.intValue();
    }
}
