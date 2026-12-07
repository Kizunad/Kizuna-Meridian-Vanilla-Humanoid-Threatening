package dev.kizuna.meridian.humanoid.fabric;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.kizuna.navigation.core.GridPos;
import dev.kizuna.navigation.core.MotionPoint;
import dev.kizuna.navigation.core.MoveEdge;
import dev.kizuna.navigation.core.MoveEndpoints;
import dev.kizuna.navigation.core.MoveKind;
import java.util.List;
import net.minecraft.world.phys.Vec3;
import org.junit.Test;

public class HumanoidPlayerPathTest {
    private static final long PLANNED_AT = 1_000;
    private static final long REFRESH_AT = PLANNED_AT + 10;
    private static final double WALK_COST = 1;
    private static final Vec3 FEET = new Vec3(0.5, 1, 0.5);
    private static final Vec3 BESIDE_ROUTE = new Vec3(1, 1, 3);
    private static final GridPos START = new GridPos(0, 1, 0);
    private static final GridPos NEXT = new GridPos(1, 1, 0);
    private static final GridPos TARGET = new GridPos(12, 1, 0);
    private static final GridPos MOVED_TARGET = new GridPos(13, 1, 0);
    private static final Vec3 WAYPOINT = new Vec3(1.5, 1, 0.5);

    @Test
    public void failedRouteWaitsForRefreshEvenWhenTheTargetMoves() {
        // 够不着的目标每次规划都把预算跑满；没路的结果要撑到刷新时刻，目标走动也不提前重算。
        var failed = new HumanoidPlayerPath.Route(TARGET, List.of(), REFRESH_AT);
        assertFalse(HumanoidPlayerPath.stale(FEET, failed, TARGET, PLANNED_AT + 1));
        assertFalse(HumanoidPlayerPath.stale(FEET, failed, MOVED_TARGET, REFRESH_AT - 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, failed, TARGET, REFRESH_AT));
    }

    @Test
    public void foundRouteReplansOnTargetMoveArrivalOrLeavingTheRoute() {
        // 有路时整条沿用：目标换格、走完最后一段或被推离路线才重算，否则用到刷新时刻。
        assertFalse(HumanoidPlayerPath.stale(FEET, found(), TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, found(), MOVED_TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(WAYPOINT, found(), TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(BESIDE_ROUTE, found(), TARGET, PLANNED_AT + 1));
        assertTrue(HumanoidPlayerPath.stale(FEET, found(), TARGET, REFRESH_AT));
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

    private static HumanoidPlayerPath.Route found() {
        // 一段平地路：从脚下走到东边一格的中心，Route 会推进下标，所以每次断言都新建。
        var endpoints = new MoveEndpoints(new MotionPoint(FEET.x, FEET.y, FEET.z),
                new MotionPoint(WAYPOINT.x, WAYPOINT.y, WAYPOINT.z));
        var edge = new MoveEdge(START, NEXT, MoveKind.WALK, WALK_COST, endpoints);
        return new HumanoidPlayerPath.Route(TARGET, List.of(edge), REFRESH_AT);
    }
}
