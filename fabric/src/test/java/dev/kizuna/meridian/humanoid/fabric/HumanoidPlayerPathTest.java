package dev.kizuna.meridian.humanoid.fabric;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.kizuna.navigation.core.GridPos;
import dev.kizuna.navigation.core.MoveKind;
import net.minecraft.world.phys.Vec3;
import org.junit.Test;

public class HumanoidPlayerPathTest {
    private static final long PLANNED_AT = 1_000;
    private static final long REFRESH_AT = PLANNED_AT + 10;
    private static final Vec3 FEET = new Vec3(0.5, 1, 0.5);
    private static final GridPos TARGET = new GridPos(12, 1, 0);
    private static final GridPos MOVED_TARGET = new GridPos(13, 1, 0);
    private static final Vec3 WAYPOINT = new Vec3(1.5, 1, 0.5);

    @Test
    public void failedRouteWaitsForRefreshEvenWhenTheTargetMoves() {
        // 够不着的目标每次规划都把预算跑满；没路的结果要撑到刷新时刻，目标走动也不提前重算。
        var failed = new HumanoidPlayerPath.Step(TARGET, null, null, REFRESH_AT);
        assertFalse(HumanoidPlayerPath.stale(FEET, failed, TARGET, PLANNED_AT + 1));
        assertFalse(HumanoidPlayerPath.stale(FEET, failed, MOVED_TARGET, REFRESH_AT - 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, failed, TARGET, REFRESH_AT));
    }

    @Test
    public void foundRouteReplansOnTargetMoveOrArrivalAtTheWaypoint() {
        // 有路时照旧：目标换格或走到路点就重算，否则沿用到刷新时刻。
        var found = new HumanoidPlayerPath.Step(TARGET, WAYPOINT, MoveKind.WALK, REFRESH_AT);
        assertFalse(HumanoidPlayerPath.stale(FEET, found, TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, found, MOVED_TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(WAYPOINT, found, TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, null, TARGET, PLANNED_AT + 1));
    }

    @Test
    public void onlyOnePlanRunsPerServerTick() {
        // 几个受控玩家同一刻都要重算时，只有第一个算，其余等下一刻。
        long tick = PLANNED_AT * 7;
        assertTrue(HumanoidPlayerPath.claimPlanning(tick));
        assertFalse(HumanoidPlayerPath.claimPlanning(tick));
        assertTrue(HumanoidPlayerPath.claimPlanning(tick + 1));
    }
}
