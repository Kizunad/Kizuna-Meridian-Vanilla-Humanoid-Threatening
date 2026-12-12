package dev.kizuna.meridian.humanoid.server;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class EscapeConfigTest {
    private static final double EPSILON = 1.0e-9;
    private static final double MORTAL_ARMS = 1300;

    @Test
    public void bundledDefaultsParse() {
        EscapeConfig config = EscapeConfigLoader.defaults();
        assertEquals(15, config.checkIntervalTicks());
        assertEquals(2, config.stuckChecks());
        assertEquals(4, config.maxProbeBlocks());
        assertEquals(2, config.maxBlocksPerColumn());
        assertEquals(3900.0, config.wattsPerHardness(), EPSILON);
        assertEquals(2, config.globalBudgetPerTick());
        assertTrue(config.breachToTarget());
        assertEquals(2.0, config.breachMaxRise(), EPSILON);
    }

    @Test
    public void breachToTargetIsAnExplicitBoolean() {
        String text = dev.kizuna.meridian.config.TomlFile.resource(EscapeConfigLoader.class,
                EscapeConfigLoader.DEFAULT_RESOURCE);
        assertFalse(EscapeConfigLoader.parse(text.replace("breach_to_target = true", "breach_to_target = false"))
                .breachToTarget());
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("breach_to_target = true", "breach_to_target = 1")));
    }

    @Test
    public void swingsFollowHardnessAndArms() {
        // 凡人双臂 1300 W：石头 1.5 → 5 下，木板 2 → 6 下，铁块 5 → 15 下；拿镐对石头 ×3 → 2 下。
        EscapeConfig config = EscapeConfigLoader.defaults();
        assertEquals(5, EscapeRules.swings(1.5, MORTAL_ARMS, false, config).getAsInt());
        assertEquals(6, EscapeRules.swings(2.0, MORTAL_ARMS, false, config).getAsInt());
        assertEquals(15, EscapeRules.swings(5.0, MORTAL_ARMS, false, config).getAsInt());
        assertEquals(2, EscapeRules.swings(1.5, MORTAL_ARMS, true, config).getAsInt());
        assertEquals(1, EscapeRules.swings(0.0, MORTAL_ARMS, false, config).getAsInt());
        assertEquals(50, EscapeRules.ticks(5, config));
    }

    @Test
    public void unbreakableOrArmlessGivesNothing() {
        EscapeConfig config = EscapeConfigLoader.defaults();
        assertFalse(EscapeRules.swings(-1.0, MORTAL_ARMS, false, config).isPresent());
        assertFalse(EscapeRules.swings(1.5, 0, false, config).isPresent());
        assertFalse(EscapeRules.swings(Double.NaN, MORTAL_ARMS, false, config).isPresent());
    }

    @Test
    public void typosAndOutOfRangeRefuseToStart() {
        String text = dev.kizuna.meridian.config.TomlFile.resource(EscapeConfigLoader.class,
                EscapeConfigLoader.DEFAULT_RESOURCE);
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("checks = 2", "checks = 2\nchecs = 3")));
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("tool_multiplier = 3.0", "tool_multiplier = 0.5")));
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("breach_max_rise = 2.0", "breach_max_rise = -1.0")));
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("global_budget_per_tick = 2", "global_budget_per_tick = -1")));
        assertThrows(IllegalArgumentException.class,
                () -> EscapeConfigLoader.parse(text.replace("max_blocks_per_column = 2", "max_blocks_per_column = 9")));
    }
}
