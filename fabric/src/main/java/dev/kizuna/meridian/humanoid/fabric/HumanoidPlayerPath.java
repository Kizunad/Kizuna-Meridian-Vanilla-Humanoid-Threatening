package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.human.protocol.pb.ControlMessages.ControlIntent;
import dev.kizuna.navigation.core.AStarPlanner;
import dev.kizuna.navigation.core.BodySize;
import dev.kizuna.navigation.core.BuiltInCapabilities;
import dev.kizuna.navigation.core.Cell;
import dev.kizuna.navigation.core.CollisionBox;
import dev.kizuna.navigation.core.DangerLayer;
import dev.kizuna.navigation.core.GridBounds;
import dev.kizuna.navigation.core.GridPos;
import dev.kizuna.navigation.core.Hazard;
import dev.kizuna.navigation.core.MoveEdge;
import dev.kizuna.navigation.core.MoveKind;
import dev.kizuna.navigation.core.MotionPoint;
import dev.kizuna.navigation.core.MovementLimits;
import dev.kizuna.navigation.core.NavGoals;
import dev.kizuna.navigation.core.NavProfile;
import dev.kizuna.navigation.core.NavRequest;
import dev.kizuna.navigation.core.SearchBudget;
import dev.kizuna.navigation.core.Terrain;
import dev.kizuna.navigation.core.VoxelGrid;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** 26.2 玩家只算路的适配层；使用寻路核心，不安装其旧版本生物导航执行器。 */
final class HumanoidPlayerPath {
    private static final int HORIZONTAL_RANGE = 20;
    private static final int VERTICAL_RANGE = 4;
    private static final int SEARCH_BUDGET = 400;
    private static final int SAFE_DROP = 2;
    private static final double ARRIVAL_RADIUS = 2;
    private static final double WAYPOINT_RADIUS = 0.25;
    private static final double OFF_ROUTE_DISTANCE = 1;
    private static final double MAX_STRIDE = 0.3;
    private static final int ROUTE_REFRESH_TICKS = 40;
    private static final int RETRY_TICKS = 15;
    private static final int WAIT_TICKS = 1;
    private static final AStarPlanner planner = new AStarPlanner(BuiltInCapabilities.all());
    private static final Map<ServerPlayer, Route> routes = new WeakHashMap<>();
    private static long plannedTick = Long.MIN_VALUE;

    private HumanoidPlayerPath() {
        // 路径不执行传送、不扣功法费用，只产生原版可执行的行走与跳跃输入。
    }

    /**
     * 写入走向，返回这个走向还能原样用几个 tick：走到当前路点之前方向不变，Human 期内重放意图不会走过头。
     * 没有走向时返回 Integer.MAX_VALUE，不限制意图有效期。
     */
    static int move(ServerPlayer player, Vec3 destination, BodySnapshot body, ControlIntent.Builder intent) {
        // 腿不能做功时停步；首版只走地面和一级普通跳，不把功法跃步当成免费移动。
        // 落水时不在地面、不求地面路线：按住跳上浮免得淹死，腿能做功就朝当前路点或目标划，上岸后再在地面重算。
        boolean legs = HumanoidFighters.legForceNewtons(body) > 0;
        if (!player.level().getFluidState(player.blockPosition()).isEmpty()) {
            intent.setJump(true);
            if (legs) {
                Route cached = routes.get(player);
                Vec3 toward = destination;
                if (cached != null && cached.current() != null) {
                    toward = waypoint(cached.current());
                }
                face(player, toward, intent);
            }
            // 水里每刻重新决策，Human 不把这次划水原样重放到岸上。
            return WAIT_TICKS;
        }
        if (!legs) {
            return Integer.MAX_VALUE;
        }
        long tick = player.level().getServer().overworld().getGameTime();
        GridPos target = position(destination);
        Route route = routes.get(player);
        boolean due = route == null || (player.onGround() && stale(player.position(), route, target, tick));
        if (due && player.onGround() && claimPlanning(tick)) {
            route = plan(player, target, tick);
            routes.put(player, route);
            due = false;
        }
        if (route == null || route.current() == null) {
            // 等落地或等规划名额时下一刻就重新决策，不让 Human 把这次站定原样重放满整段有效期。
            return due ? WAIT_TICKS : Integer.MAX_VALUE;
        }
        return steer(player, route.current(), intent);
    }

    static boolean stale(Vec3 position, Route route, GridPos target, long tick) {
        // 失败的规划到期才重试，目标走动也不提前；成功的路先跨过已到的路点，再看目标换格、走完、偏离或到期。
        if (route == null) {
            return true;
        }
        if (route.failed()) {
            return tick >= route.expiresTick();
        }
        if (!route.destination().equals(target) || tick >= route.expiresTick()) {
            return true;
        }
        while (route.current() != null && reached(position, route.current())) {
            route.advance();
        }
        MoveEdge current = route.current();
        return current == null || offRoute(position, current);
    }

    static boolean claimPlanning(long tick) {
        // 一次规划最坏要几十毫秒，全服每刻只算一次，其余受控玩家沿用上一段或等下一刻。
        if (tick == plannedTick) {
            return false;
        }
        plannedTick = tick;
        return true;
    }

    private static Route plan(ServerPlayer player, GridPos target, long tick) {
        // 整条路留着沿用；规划不出来也记下，隔一段再试，不在每个落地 tick 烧满预算。
        GridPos start = position(player.position());
        var profile = new NavProfile(new BodySize(player.getBbWidth(), player.getBbHeight()),
                new MovementLimits(1, 1, SAFE_DROP, 0), Set.of());
        var request = new NavRequest(start, NavGoals.within(target, ARRIVAL_RADIUS), profile,
                List.of(DangerLayer.INSTANCE), new SearchBudget(SEARCH_BUDGET, HORIZONTAL_RANGE));
        var planned = planner.plan(new WorldGrid(player.level(), start), request).plan();
        if (planned.isEmpty() || planned.get().edges().isEmpty()) {
            return new Route(target, List.of(), tick + RETRY_TICKS);
        }
        return new Route(target, planned.get().edges(), tick + ROUTE_REFRESH_TICKS);
    }

    private static int steer(ServerPlayer player, MoveEdge edge, ControlIntent.Builder intent) {
        // 走向相对当前攻击视角换算，绕障碍时不会把正在施放的式转向路径拐点。
        double distance = face(player, waypoint(edge), intent);
        if (distance <= WAYPOINT_RADIUS) {
            return Integer.MAX_VALUE;
        }
        intent.setJump(player.onGround() && edge.kind().equals(MoveKind.JUMP_UP));
        return Math.max(1, (int) ((distance - WAYPOINT_RADIUS) / MAX_STRIDE));
    }

    private static double face(ServerPlayer player, Vec3 target, ControlIntent.Builder intent) {
        // 把朝目标的水平方向换算成相对当前视角的前后、左右输入；已经到了就不给输入。返回平面距离。
        Vec3 offset = target.subtract(player.position());
        double distance = offset.horizontalDistance();
        if (distance <= WAYPOINT_RADIUS) {
            return distance;
        }
        double yaw = Math.toRadians(intent.getYaw());
        double sine = Math.sin(yaw);
        double cosine = Math.cos(yaw);
        intent.setForward((float) ((offset.z * cosine - offset.x * sine) / distance));
        intent.setSideways((float) ((offset.x * cosine + offset.z * sine) / distance));
        return distance;
    }

    static void clear(ServerPlayer player) {
        // 新会话不得沿用旧目标的半段跳跃或导航。
        routes.remove(player);
    }

    private static Vec3 waypoint(MoveEdge edge) {
        MotionPoint feet = edge.endpoints().to();
        return new Vec3(feet.x(), feet.y(), feet.z());
    }

    private static boolean reached(Vec3 position, MoveEdge edge) {
        // 到了路点附近，或者沿这一段已经走过了路点，都算到了。
        return horizontalDistance(position, waypoint(edge)) <= WAYPOINT_RADIUS || along(position, edge) > 1;
    }

    private static boolean offRoute(Vec3 position, MoveEdge edge) {
        // 平面上离当前这一段超过一格就算走偏，被推开或卡住都会重算。
        MotionPoint from = edge.endpoints().from();
        MotionPoint to = edge.endpoints().to();
        double along = Math.clamp(along(position, edge), 0, 1);
        double gapX = position.x - from.x() - along * (to.x() - from.x());
        double gapZ = position.z - from.z() - along * (to.z() - from.z());
        return gapX * gapX + gapZ * gapZ > OFF_ROUTE_DISTANCE * OFF_ROUTE_DISTANCE;
    }

    private static double along(Vec3 position, MoveEdge edge) {
        // 平面投影到这一段上的比例：0 是起点，1 是路点；竖直的段算作已在起点。
        MotionPoint from = edge.endpoints().from();
        MotionPoint to = edge.endpoints().to();
        double segmentX = to.x() - from.x();
        double segmentZ = to.z() - from.z();
        double lengthSquared = segmentX * segmentX + segmentZ * segmentZ;
        if (lengthSquared == 0) {
            return 0;
        }
        return ((position.x - from.x()) * segmentX + (position.z - from.z()) * segmentZ) / lengthSquared;
    }

    private static double horizontalDistance(Vec3 from, Vec3 to) {
        // 到达判定只看平面距离，实际台阶高度交给原版跳跃与碰撞处理。
        return to.subtract(from).horizontalDistance();
    }

    static GridPos position(Vec3 position) {
        // 地面节点使用脚底上取整，半砖和土径由核心碰撞几何计算真实高度。
        return new GridPos((int) Math.floor(position.x), (int) Math.ceil(position.y), (int) Math.floor(position.z));
    }

    /** 一次规划的结果；edges 为空表示失败，到期前不重试。 */
    static final class Route {
        private final GridPos destination;
        private final List<MoveEdge> edges;
        private final long expiresTick;
        private int index;

        Route(GridPos destination, List<MoveEdge> edges, long expiresTick) {
            this.destination = destination;
            this.edges = edges;
            this.expiresTick = expiresTick;
        }

        private GridPos destination() {
            return destination;
        }

        private long expiresTick() {
            return expiresTick;
        }

        private boolean failed() {
            return edges.isEmpty();
        }

        private MoveEdge current() {
            if (index < edges.size()) {
                return edges.get(index);
            }
            return null;
        }

        private void advance() {
            index++;
        }
    }

    /** 一次规划的有界读格；边界算一次，空气和没有碰撞的方块共用同一个空格。 */
    private static final class WorldGrid implements VoxelGrid {
        private final Level level;
        private final GridBounds bounds;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        private WorldGrid(Level level, GridPos origin) {
            // 有界读取防止一帧决策遍历整片世界。
            this.level = level;
            int x = origin.x();
            int y = origin.y();
            int z = origin.z();
            var minimum = new GridPos(x - HORIZONTAL_RANGE, y - VERTICAL_RANGE, z - HORIZONTAL_RANGE);
            var maximum = new GridPos(x + HORIZONTAL_RANGE, y + VERTICAL_RANGE, z + HORIZONTAL_RANGE);
            bounds = new GridBounds(minimum, maximum);
        }

        @Override
        public GridBounds bounds() {
            return bounds;
        }

        @Override
        public Cell cellAt(GridPos position) {
            // 不加载未生成区块；流体与火类危险禁止进入，碰撞箱来自当前原版方块形状。
            var pos = cursor.set(position.x(), position.y(), position.z());
            if (!level.hasChunkAt(pos)) {
                return Cell.SOLID;
            }
            var state = level.getBlockState(pos);
            if (state.isAir()) {
                return Cell.AIR;
            }
            if (!state.getFluidState().isEmpty()) {
                return new Cell(Terrain.WATER, Hazard.OTHER);
            }
            Hazard hazard = Hazard.NONE;
            if (state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.LAVA)
                    || state.is(Blocks.CACTUS) || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.POWDER_SNOW)) {
                hazard = Hazard.OTHER;
            }
            var shape = state.getCollisionShape(level, pos);
            if (shape.isEmpty() && hazard == Hazard.NONE) {
                return Cell.AIR;
            }
            var boxes = shape.toAabbs().stream()
                    .map(box -> new CollisionBox(new MotionPoint(box.minX, box.minY, box.minZ),
                            new MotionPoint(box.maxX, box.maxY, box.maxZ))).toList();
            Terrain terrain = Terrain.AIR;
            if (!boxes.isEmpty()) {
                terrain = Terrain.SOLID;
            }
            return new Cell(terrain, hazard, boxes);
        }
    }
}
