package dev.kizuna.meridian.humanoid.fabric;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 过路的人沿一串路点走过去，不是冲着谁来的（冲着人来的见 {@link HumanoidApproaches}）：在所有玩家都看不见的地方现身，
 * 一段一段寻路往前走，可以站住说话、说完接着走；走到头、又没人看得见时才消失。走不动时只在没人看得见的时候往前挪，
 * 一直走不动就掉头往回走，再走不动就撤走。发起方用 {@link #pause}、{@link #resume} 叫停和放行，
 * 要自己接管（开打、逃跑、跟着人走）就 {@link #release}。只在服务端主线程用。
 * <p>
 * 镇上的人也走这一套，差别都写在 {@link Journey} 里：路点可以定高（屋里、门洞、檐下），收尾可以是进门或到了交还；
 * 已经在场的人用 {@link #take} 上路，怎么收场由 {@link #whenOver} 告诉发起方，重进服后由 {@link #claim} 认回来。
 */
public final class HumanoidTravels {
    /** 走在路上的人带这个标签；重进服后没人认领的按撤走处理。 */
    public static final String TRAVELLER_TAG = "meridian_humanoid.travelling";
    /** 现身处离最近的玩家至少几格。 */
    public static final double NEAREST = 48;
    /** 现身处离最近的玩家至多几格；再远就没人看得到这一趟，也不该有身体。 */
    public static final double FARTHEST = 96;
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/travel");
    private static final int STEP_TICKS = 10;
    /** 离一个路点这么近就算到了。 */
    private static final double REACHED = 3;
    /** 一次寻路往前看多远。 */
    private static final double STRIDE = 14;
    private static final double PROGRESS = 1;
    private static final int STUCK_TICKS = 100;
    /** 掉头以前在有人看见的地方最多干站多久。 */
    private static final int BLOCKED_TICKS = 400;
    /** 要在最后一处站定、进门的，离它这么近才算到；高低差不到一格。 */
    private static final double ARRIVED = 0.8;
    /** 站到离正中这么近为止，最多挪这么多刻。 */
    private static final double CENTERED = 0.15;
    private static final int CENTERING = 20;
    /** 定高的路点上下这么多格里找落脚。 */
    private static final int FOOTING = 2;
    /** 人离门这么远以后才随手关上。 */
    private static final double THROUGH = 1.2;
    /** 门口这一格四边让开这么多，挨着门框站的不算挡门。 */
    private static final double DOORWAY = 0.15;
    /** 四周这么远都没有玩家，就不必再有身体。 */
    private static final double LONELY = 128;
    private static final Map<UUID, Travel> TRAVELS = new HashMap<>();
    private static final Map<UUID, Integer> ORPHANS = new HashMap<>();
    private static final List<Predicate<Mob>> CLAIMS = new ArrayList<>();

    /** 走到哪一步。 */
    public enum Phase {
        /** 在走。 */
        WALKING,
        /** 被叫停，站着，AI 已关。 */
        PAUSED
    }

    /** 走到最后一个路点以后怎么办。 */
    public enum Finish {
        /** 没人看见就消失，有人看着就撤走，走远了再消失。 */
        FADE,
        /**
         * 进了门就消失，有人盯着门看也一样：身后的门关上、头上有顶、谁也看不见他了才收。
         * 最后一个路点要在屋里、门板后头。过了 {@link #STUCK_TICKS} 刻还有人看得见，就站在那儿交还。
         */
        ENTER,
        /** 站定、关掉 AI，交还发起方。 */
        HAND_BACK
    }

    /** 一趟路是怎么完的。 */
    public enum Outcome {
        /** 到了最后一处，站着交还。 */
        ARRIVED,
        /** 进门消失。 */
        ENTERED,
        /** 走到头：没人看见的已经消失，有人看着的已经转成撤走。 */
        FADED,
        /** 四周没有玩家了，收起。 */
        FAR,
        /** 走不通。收尾是 {@link Finish#FADE} 的已经撤走；别的站在原地交还。 */
        BLOCKED,
        DIED,
        /** 身体随区块卸了，回来时走 {@link #claim}。 */
        UNLOADED,
        /** 发起方 {@link #release}，或身体被别处收走。 */
        RELEASED
    }

    /** 一趟路完了。mob 可能已经移除，位置仍读得到。 */
    @FunctionalInterface
    public interface Ending {
        void over(Mob mob, Outcome outcome);
    }

    /**
     * 一个路点。
     *
     * @param fixed 定高：照 at 的高低上下两格里找落脚，屋里、门洞、檐下用它；否则只看横竖位置，落在当时的地表
     */
    public record Stop(BlockPos at, boolean fixed) {
        public static Stop surface(BlockPos at) {
            return new Stop(at, false /* fixed */);
        }

        public static Stop fixed(BlockPos at) {
            return new Stop(at, true /* fixed */);
        }
    }

    /**
     * 一趟路。
     *
     * @param stops 依次要经过的地方；相邻两处宜在十来格以内。有定高路点的一趟，路上的木门会自己开、过了随手关，铁门、栅栏门不开
     * @param haste 快慢，1 是常人步行，2 是两倍快
     */
    public record Journey(List<Stop> stops, double haste, Finish finish) {
        public Journey {
            stops = List.copyOf(stops);
            if (stops.size() < 2 || !(haste > 0)) {
                throw new IllegalArgumentException("一趟路至少两个路点、快慢要大于零：" + stops.size() + " 个，" + haste);
            }
        }

        /** 全按地表走，走到头没人看见就消失。 */
        public Journey(List<BlockPos> points, double haste) {
            this(points.stream().map(Stop::surface).toList(), haste, Finish.FADE);
        }

        public List<BlockPos> points() {
            return stops.stream().map(Stop::at).toList();
        }

        private boolean indoors() {
            return stops.stream().anyMatch(Stop::fixed);
        }
    }

    private static final class Travel {
        private Mob mob;
        private Journey journey;
        private int next;
        private Stop detour;
        private Phase phase = Phase.WALKING;
        private double best = Double.MAX_VALUE;
        private int movedAt;
        private boolean turned;
        /** 这一段正往哪走；停着、站着等人时为空。 */
        private BlockPos heading;
        /** 刚放行、刚换了路，不等下一拍就迈步。 */
        private boolean due;
        private int nudgedAt;
        private Ending ending;
        /** 到了最后一处，正挪到那一格的正中、等着收。 */
        private boolean settling;
        /** 走到跟前时关着、过去以后要关回去的门。 */
        private final Set<BlockPos> opened = new HashSet<>();
        /** 上路前他的导航会不会开门；还没改过时为空。 */
        private Boolean opens;

        private Travel(Mob mob, Journey journey, int next, int now) {
            this.mob = mob;
            this.journey = journey;
            this.next = next;
            this.movedAt = now;
        }
    }

    private HumanoidTravels() {
        // 只有静态登记表，服务端主线程读写。
    }

    static void register() {
        ServerTickEvents.END_SERVER_TICK.register(HumanoidTravels::tick);
        // 加载回调里不能删实体也不能改它的 AI，先记下，下一步再看还有没有人认领。
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob && entity.entityTags().contains(TRAVELLER_TAG)
                    && !TRAVELS.containsKey(entity.getUUID())) {
                ORPHANS.put(entity.getUUID(), level.getServer().getTickCount());
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            TRAVELS.clear();
            ORPHANS.clear();
        });
    }

    /**
     * 从路的起头往后数，第一个能现身的路点：站得住、在跑实体刻、所有玩家都看不见、离最近的玩家
     * {@link #NEAREST}–{@link #FARTHEST} 格，后面还有路可走。没有为空，发起方可以把路倒过来再问一次。
     */
    public static Optional<Integer> start(ServerLevel level, List<BlockPos> points) {
        for (int i = 0; i + 1 < points.size(); i++) {
            Optional<BlockPos> ground = ground(level, points.get(i));
            if (ground.isPresent() && hidden(level, ground.get())) {
                return Optional.of(i);
            }
        }
        return Optional.empty();
    }

    /** 同伙现身用：feet 四周两格内另一处同样能现身的地方，taken 里的不要。 */
    public static Optional<BlockPos> beside(ServerLevel level, BlockPos feet, List<BlockPos> taken) {
        for (BlockPos column : BlockPos.withinManhattan(feet, 2, 0, 2)) {
            Optional<BlockPos> ground = ground(level, column.immutable());
            if (ground.isPresent() && !taken.contains(ground.get()) && !ground.get().equals(feet)
                    && hidden(level, ground.get())) {
                return ground;
            }
        }
        return Optional.empty();
    }

    /** 这一列的地表，能站人才有。 */
    public static Optional<BlockPos> ground(ServerLevel level, BlockPos column) {
        if (!level.isLoaded(column)) {
            return Optional.empty();
        }
        BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
        return CrisisArrivals.standable(level, ground) ? Optional.of(ground) : Optional.empty();
    }

    /** feet 这一格站着的人此刻没有玩家看得见：在他们身后，或者被方块挡着。从屋里现身以前自己问一声。 */
    public static boolean unseen(ServerLevel level, BlockPos feet) {
        return HumanoidApproaches.unwatched(level, Vec3.atBottomCenterOf(feet), FARTHEST);
    }

    /** 落脚处：定高的在上下两格里找，正好是木门的那格也算；否则是这一列的地表。 */
    private static Optional<BlockPos> footing(ServerLevel level, Stop stop) {
        if (!stop.fixed()) {
            return ground(level, stop.at());
        }
        if (!level.isLoaded(stop.at())) {
            return Optional.empty();
        }
        for (int off = 0; off <= FOOTING; off++) {
            for (BlockPos feet : List.of(stop.at().below(off), stop.at().above(off))) {
                if (CrisisArrivals.standable(level, feet) || DoorBlock.isWoodenDoor(level, feet)
                        && level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)) {
                    return Optional.of(feet);
                }
            }
        }
        return Optional.empty();
    }

    private static boolean hidden(ServerLevel level, BlockPos ground) {
        Vec3 feet = Vec3.atBottomCenterOf(ground);
        double nearest = nearest(level, feet);
        return nearest >= NEAREST && nearest <= FARTHEST && level.isPositionEntityTicking(ground)
                && !HumanoidApproaches.cliff(level, ground) && HumanoidApproaches.unwatched(level, feet, FARTHEST);
    }

    private static double nearest(ServerLevel level, Vec3 feet) {
        return level.players().stream().filter(player -> !player.isSpectator())
                .mapToDouble(player -> player.position().distanceTo(feet)).min().orElse(Double.MAX_VALUE);
    }

    /**
     * 在 feet 现身，从第 next 个路点起沿路走；站不下、走不通时为空，什么也不留。现身处由 {@link #start}、{@link #beside} 给出，
     * 也可以是自己挑的屋里一格：这里不查有没有人看见，先用 {@link #unseen} 问过。
     * 一趟路可以几个人走，各用各的 visit。
     */
    public static <T extends Mob> Optional<T> embark(ServerLevel level, BlockPos feet, UUID visit, Component name,
                                                     HumanoidVisitors.Guest<T> form, Journey journey, int next) {
        if (TRAVELS.containsKey(visit)) {
            return Optional.empty();
        }
        Optional<T> arrived = HumanoidVisitors.arrive(level, feet, visit, name, form);
        if (arrived.isEmpty()) {
            return Optional.empty();
        }
        T mob = arrived.get();
        // 落在实体分区还不可访问的区块里的不要，和走来的来客同一个道理。
        if (level.getEntity(visit) != mob || !begin(level, visit, mob, journey, next)) {
            HumanoidVisitors.depart(level, visit);
            return Optional.empty();
        }
        LOGGER.info("过路人 {} 从 {} 上路，还有 {} 个路点", visit, feet, journey.stops().size() - TRAVELS.get(visit).next);
        return Optional.of(mob);
    }

    /**
     * 让已经在场的人上路，从头一个路点走起：到了交还的、{@link #claim} 认回来的都用它。人要是经 {@link HumanoidVisitors#arrive}
     * 现身的。已经在路上、走不通时返回 false，人照原样站着。
     */
    public static boolean take(Mob mob, Journey journey) {
        UUID visit = mob.getUUID();
        if (TRAVELS.containsKey(visit) || !mob.isAlive() || !mob.entityTags().contains(HumanoidVisitors.VISITOR)
                || !(mob.level() instanceof ServerLevel level)) {
            return false;
        }
        boolean still = mob.isNoAi();
        if (!begin(level, visit, mob, journey, 0)) {
            mob.setNoAi(still);
            return false;
        }
        return true;
    }

    private static boolean begin(ServerLevel level, UUID visit, Mob mob, Journey journey, int next) {
        HumanoidApproaches.reach(mob, STRIDE);
        mob.setNoAi(false /* noAi */);
        int now = level.getServer().getTickCount();
        var travel = new Travel(mob, journey, Math.clamp(next, 0, journey.stops().size() - 1), now);
        // 屋里起步的头一个路点多半就在脚下，先略过去，免得往自己站的地方寻路。
        while (journey.indoors() && travel.next + 1 < journey.stops().size() && passed(travel, travel.next)) {
            travel.next++;
        }
        Optional<BlockPos> goal = goal(level, travel);
        // 刚生成的还没走过一刻，不算着地，原版地面导航对不着地的一律不寻路；落脚点本来就是实心地面。
        mob.setOnGround(true);
        useDoors(travel);
        if (goal.isEmpty() || mob.getNavigation().createPath(goal.get(), 1) == null) {
            forgetDoors(travel);
            return false;
        }
        mob.addTag(TRAVELLER_TAG);
        TRAVELS.put(visit, travel);
        steer(travel, goal.get());
        return true;
    }

    /** 这一趟完了告诉 then 一声；中途换路、绕道都还算同一趟。再登记一次顶掉前一个，停服不告诉。 */
    public static void whenOver(UUID visit, Ending then) {
        Travel travel = TRAVELS.get(visit);
        if (travel != null) {
            travel.ending = then;
        }
    }

    /**
     * 登记「重进服、区块重新加载后，这个人是我的」。owner 认得就自己安排（{@link #take} 接着走、站着、收掉），返回 true；
     * 谁都不认的转成撤走。只在模组初始化时登记。
     */
    public static void claim(Predicate<Mob> owner) {
        CLAIMS.add(owner);
    }

    /** 走到哪一步；没在走、已经消失、已经放手的为空。 */
    public static Optional<Phase> phase(UUID visit) {
        return Optional.ofNullable(TRAVELS.get(visit)).map(travel -> travel.phase);
    }

    /** 还要经过的路点，从下一个起；发起方另走别的去处时拿它接回原路。 */
    public static List<BlockPos> ahead(UUID visit) {
        Travel travel = TRAVELS.get(visit);
        return rest(travel).stream().map(Stop::at).toList();
    }

    /** 同上，带着定不定高。 */
    public static List<Stop> stopsAhead(UUID visit) {
        return rest(TRAVELS.get(visit));
    }

    private static List<Stop> rest(Travel travel) {
        return travel == null ? List.of() : travel.journey.stops().subList(travel.next, travel.journey.stops().size());
    }

    /** 站住，转向 to，关掉 AI。 */
    public static void pause(UUID visit, LivingEntity to) {
        Travel travel = TRAVELS.get(visit);
        if (travel == null) {
            return;
        }
        travel.phase = Phase.PAUSED;
        stand(travel);
        HumanoidApproaches.face(travel.mob, to);
        HumanoidVisitors.halt(travel.mob);
    }

    /** 接着走。 */
    public static void resume(UUID visit) {
        Travel travel = TRAVELS.get(visit);
        if (travel != null && travel.phase == Phase.PAUSED) {
            travel.phase = Phase.WALKING;
            travel.mob.setNoAi(false /* noAi */);
            settle(travel, travel.mob.level().getServer().getTickCount());
            travel.due = true;
        }
    }

    /** 换一条路走，从它的头一个路点起；停着的照旧停着。 */
    public static void reroute(UUID visit, Journey journey) {
        Travel travel = TRAVELS.get(visit);
        if (travel != null) {
            travel.journey = journey;
            travel.next = 0;
            travel.detour = null;
            travel.turned = false;
            travel.heading = null;
            travel.due = true;
            if (travel.settling) {
                travel.settling = false;
                travel.mob.setNoAi(false /* noAi */);
            }
            useDoors(travel);
            settle(travel, travel.mob.level().getServer().getTickCount());
        }
    }

    /**
     * 先离开路走到 to 跟前，再从 after 的头一个路点接着走；停着的照旧停着。去找人说话用它：
     * 直接把人的位置塞进路点里，离路远的会被当成走过了头略过去。到了跟前就在那儿等，
     * 发起方 {@link #STUCK_TICKS} 刻没有下文，或者一直走不到，就不去了。人在动的话隔一会儿重叫一次。
     */
    public static void detour(UUID visit, BlockPos to, Journey after) {
        detour(visit, Stop.surface(to), after);
    }

    /** 同上，去处可以定高。 */
    public static void detour(UUID visit, Stop to, Journey after) {
        reroute(visit, after);
        Travel travel = TRAVELS.get(visit);
        if (travel != null) {
            travel.detour = to;
        }
    }

    /** 发起方接管，放掉这一趟的记录（不动实体，停着的仍关着 AI）。 */
    public static void release(UUID visit) {
        Travel travel = TRAVELS.get(visit);
        if (travel != null) {
            finish(visit, travel, Outcome.RELEASED);
        }
    }

    /** 放掉记录、关上自己推开的门，告诉发起方。人的去留由调用处先办好。 */
    private static void finish(UUID visit, Travel travel, Outcome outcome) {
        TRAVELS.remove(visit, travel);
        // 随区块卸掉的留着标签，回来时才认得出。
        if (outcome != Outcome.UNLOADED) {
            travel.mob.removeTag(TRAVELLER_TAG);
        }
        forgetDoors(travel);
        if (travel.ending != null) {
            travel.ending.over(travel.mob, outcome);
        }
    }

    /** 这一个是不是正沿路走着或停在半路。 */
    public static boolean travelling(Mob mob) {
        return TRAVELS.containsKey(mob.getUUID());
    }

    /** 全服此刻在路上的过路人。 */
    public static int travellers() {
        return TRAVELS.size();
    }

    static void tick(MinecraftServer server) {
        int now = server.getTickCount();
        boolean beat = now % STEP_TICKS == 0;
        if (beat) {
            adoptOrphans(server);
        }
        for (Map.Entry<UUID, Travel> entry : Map.copyOf(TRAVELS).entrySet()) {
            Travel travel = entry.getValue();
            if (travel.opens != null) {
                // 卫道士的原版 AI 每刻都把「会开门」关掉；这里每刻开回来，路上重算的路才照样过得了门。
                travel.mob.getNavigation().setCanOpenDoors(true);
            }
            if (beat || travel.due || travel.settling || halted(travel, now) || through(travel)) {
                travel.due = false;
                step(entry.getKey(), travel, now);
            }
            if (travel.opens != null) {
                passDoors(travel);
            }
        }
    }

    /**
     * 半路上寻路自己停了。原版村民每走 150–250 刻就强制停一次，等到下一拍再走会当场顿住几刻，
     * 挂着的步子和肩上的东西都跟着晃一下，所以马上接上。真走不通的一拍里只多试一次。
     */
    private static boolean halted(Travel travel, int now) {
        if (travel.phase == Phase.PAUSED || travel.heading == null || now - travel.nudgedAt < STEP_TICKS
                || !travel.mob.getNavigation().isDone() || flat(travel.mob, travel.heading) <= REACHED) {
            return false;
        }
        travel.nudgedAt = now;
        return true;
    }

    /** 定高的路点一到就往下一个去，不等下一拍，免得在门口一顿一顿。 */
    private static boolean through(Travel travel) {
        return travel.phase == Phase.WALKING && travel.detour == null && travel.next < travel.journey.stops().size()
                && travel.journey.stops().get(travel.next).fixed() && passed(travel, travel.next);
    }

    private static void step(UUID visit, Travel travel, int now) {
        Mob mob = travel.mob;
        if (mob.isRemoved() || !mob.isAlive()) {
            var reason = mob.getRemovalReason();
            finish(visit, travel, mob.isDeadOrDying() ? Outcome.DIED
                    : reason != null && reason.shouldSave() ? Outcome.UNLOADED : Outcome.RELEASED);
            return;
        }
        ServerLevel level = (ServerLevel) mob.level();
        if (nearest(level, mob.position()) > LONELY) {
            vanish(visit, travel, Outcome.FAR);
            return;
        }
        if (travel.phase == Phase.PAUSED) {
            return;
        }
        mob.setTarget(null);
        if (travel.detour != null && detouring(travel, level, now)) {
            return;
        }
        List<Stop> stops = travel.journey.stops();
        while (travel.next < stops.size() && passed(travel, travel.next)) {
            travel.next++;
            settle(travel, now);
        }
        boolean fades = travel.journey.finish() == Finish.FADE;
        if (travel.next >= stops.size() && !fades) {
            settleIn(visit, travel, level, now);
            return;
        }
        Optional<BlockPos> goal = goal(level, travel);
        if (travel.next >= stops.size() || goal.isEmpty() && fades) {
            // 走到头，或者前头没载入了：没人看得见就消失，有人看着就照撤走的规矩走远。
            leave(visit, travel, travel.next >= stops.size() ? Outcome.FADED : Outcome.BLOCKED);
            return;
        }
        double distance = apart(mob, stops.get(travel.next));
        if (distance < travel.best - PROGRESS) {
            travel.best = distance;
            travel.movedAt = now;
        } else if (now - travel.movedAt >= STUCK_TICKS && !blocked(visit, travel, level, now)) {
            return;
        }
        if (goal.isEmpty()) {
            stand(travel);
            return;
        }
        steer(travel, onward(level, travel).orElse(goal.get()));
    }

    /** 站到了最后一处：交还，或者等门关上、谁也看不见了再收。 */
    private static void settleIn(UUID visit, Travel travel, ServerLevel level, int now) {
        Mob mob = travel.mob;
        if (!mob.isNoAi()) {
            travel.settling = true;
            BlockPos last = travel.journey.stops().getLast().at();
            stand(travel);
            if (flat(mob, last) > CENTERED && now - travel.movedAt < CENTERING) {
                // 寻路停在离正中半格以内，剩下这点自己挪；站偏了会挡着门。
                mob.getMoveControl().setWantedPosition(last.getX() + 0.5, mob.getY(), last.getZ() + 0.5, speed(travel));
                return;
            }
            HumanoidVisitors.halt(mob);
        }
        if (travel.journey.finish() == Finish.ENTER) {
            shutDoors(travel, 0, Set.of());
            BlockPos feet = mob.blockPosition();
            boolean roofed = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, feet).getY() > feet.getY() + 1;
            if (roofed && HumanoidApproaches.unwatched(level, mob.position(), FARTHEST)) {
                vanish(visit, travel, Outcome.ENTERED);
                return;
            }
            if (now - travel.movedAt < STUCK_TICKS) {
                return;
            }
        }
        finish(visit, travel, Outcome.ARRIVED);
    }

    /** 正往路外的那一处去。返回 false 是不去了，接着走路。 */
    private static boolean detouring(Travel travel, ServerLevel level, int now) {
        Optional<BlockPos> goal = footing(level, travel.detour).filter(level::isPositionEntityTicking);
        double distance = apart(travel.mob, travel.detour);
        if (distance < travel.best - PROGRESS) {
            travel.best = distance;
            travel.movedAt = now;
        }
        if (goal.isEmpty() || now - travel.movedAt >= STUCK_TICKS) {
            travel.detour = null;
            travel.heading = null;
            settle(travel, now);
            return false;
        }
        if (distance > REACHED) {
            steer(travel, goal.get());
        } else {
            stand(travel);
        }
        return true;
    }

    private static void stand(Travel travel) {
        Mob mob = travel.mob;
        travel.heading = null;
        if (mob.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            mob.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        }
        mob.getNavigation().stop();
    }

    /** 这个路点算过了：走到跟前，或者离再下一个更近了（路点被占、站不住时从旁边绕过去的）。 */
    private static boolean passed(Travel travel, int at) {
        List<Stop> stops = travel.journey.stops();
        double distance = apart(travel.mob, stops.get(at));
        if (at + 1 == stops.size() && travel.journey.finish() != Finish.FADE) {
            Vec3 feet = travel.mob.position();
            return flat(travel.mob, stops.get(at).at()) <= ARRIVED && footing((ServerLevel) travel.mob.level(), stops.get(at))
                    .filter(ground -> Math.abs(ground.getY() - feet.y) < 1).isPresent();
        }
        return distance <= REACHED || at + 1 < stops.size() && apart(travel.mob, stops.get(at + 1)) < distance;
    }

    /** 走不动了。返回还接不接着走。 */
    private static boolean blocked(UUID visit, Travel travel, ServerLevel level, int now) {
        Mob mob = travel.mob;
        if (HumanoidApproaches.unwatched(level, mob.position(), FARTHEST) && skip(travel, level)) {
            travel.heading = null;
            settle(travel, now);
            return true;
        }
        if (now - travel.movedAt < BLOCKED_TICKS) {
            return true;
        }
        if (travel.journey.finish() != Finish.FADE && travel.ending != null) {
            // 有去处的人不掉头，站住交还，去哪由发起方定。
            LOGGER.info("过路人 {} 在 {} 走不过去，交还", visit, mob.blockPosition());
            stand(travel);
            HumanoidVisitors.halt(mob);
            finish(visit, travel, Outcome.BLOCKED);
            return false;
        }
        if (travel.turned || travel.journey.finish() != Finish.FADE) {
            LOGGER.info("过路人 {} 走不通，撤走", visit);
            leave(visit, travel, Outcome.BLOCKED);
            return false;
        }
        LOGGER.info("过路人 {} 在 {} 走不过去，掉头", visit, mob.blockPosition());
        travel.turned = true;
        List<Stop> back = travel.journey.stops().subList(0, Math.max(2, travel.next)).reversed();
        travel.journey = new Journey(back, travel.journey.haste(), Finish.FADE);
        travel.next = 0;
        travel.heading = null;
        settle(travel, now);
        return true;
    }

    /** 没人看见时往前挪到下一处同样没人看见、站得住的路点。 */
    private static boolean skip(Travel travel, ServerLevel level) {
        List<Stop> stops = travel.journey.stops();
        for (int i = travel.next; i < stops.size(); i++) {
            double distance = apart(travel.mob, stops.get(i));
            if (distance > STRIDE) {
                return false;
            }
            Optional<BlockPos> ground = footing(level, stops.get(i));
            if (ground.isPresent() && distance > REACHED && level.isPositionEntityTicking(ground.get())
                    && HumanoidApproaches.unwatched(level, Vec3.atBottomCenterOf(ground.get()), FARTHEST)) {
                Vec3 to = Vec3.atBottomCenterOf(ground.get());
                travel.mob.getNavigation().stop();
                travel.mob.teleportTo(to.x, to.y, to.z);
                travel.next = i;
                return true;
            }
        }
        return false;
    }

    private static void settle(Travel travel, int now) {
        // 换了目标路点：重新量离它多远，走不动的计时也从头算。
        travel.best = Double.MAX_VALUE;
        travel.movedAt = now;
    }

    /** 这一段往哪走：从下一个路点往前数，{@link #STRIDE} 格以内最远、站得住的一个。定高的挨个走到，不越过去。 */
    private static Optional<BlockPos> goal(ServerLevel level, Travel travel) {
        List<Stop> stops = travel.journey.stops();
        Optional<BlockPos> found = Optional.empty();
        for (int i = travel.next; i < stops.size(); i++) {
            if (i > travel.next && apart(travel.mob, stops.get(i)) > STRIDE) {
                break;
            }
            Optional<BlockPos> ground = footing(level, stops.get(i)).filter(level::isPositionEntityTicking);
            if (ground.isPresent()) {
                found = ground;
                if (stops.get(i).fixed()) {
                    break;
                }
            }
        }
        return found;
    }

    /**
     * 定下的去处走过一半才换下一个。每一拍都往前挪的话，从路外回来的人目标总在正前方，会贴着路平行走，收不回路上。
     */
    private static Optional<BlockPos> onward(ServerLevel level, Travel travel) {
        return travel.heading != null && flat(travel.mob, travel.heading) > STRIDE / 2
                ? Optional.of(travel.heading) : goal(level, travel);
    }

    private static double flat(Mob mob, BlockPos point) {
        return Math.hypot(point.getX() + 0.5 - mob.getX(), point.getZ() + 0.5 - mob.getZ());
    }

    /** 离一个路点多远；定高的连高低一起算，免得隔着楼板就当走到了。 */
    private static double apart(Mob mob, Stop stop) {
        double flat = flat(mob, stop.at());
        return stop.fixed() ? Math.hypot(flat, stop.at().getY() - mob.getY()) : flat;
    }

    private static double speed(Travel travel) {
        // 原版地面移动的实际速度随倍率的平方涨，所以快慢开方再乘上去。
        return HumanoidVisitors.pace(travel.mob) * Math.sqrt(travel.journey.haste());
    }

    private static void steer(Travel travel, BlockPos goal) {
        double speed = speed(travel);
        Mob mob = travel.mob;
        travel.heading = goal;
        // 要站定、进门的最后一段走到那一格为止，别的差一格就算到。
        Stop last = travel.journey.stops().getLast();
        int close = travel.journey.finish() != Finish.FADE && travel.detour == null && goal.getX() == last.at().getX()
                && goal.getZ() == last.at().getZ() ? 0 : 1;
        if (mob.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            mob.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(goal, (float) speed, close));
        }
        mob.getNavigation().moveTo(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5, close, speed);
    }

    private static void leave(UUID visit, Travel travel, Outcome outcome) {
        Mob mob = travel.mob;
        if (HumanoidApproaches.unwatched(mob.level(), mob.position(), FARTHEST)) {
            vanish(visit, travel, outcome);
            return;
        }
        TRAVELS.remove(visit);
        mob.removeTag(TRAVELLER_TAG);
        Player nearest = mob.level().getNearestPlayer(mob, -1);
        HumanoidVisitors.withdraw(mob, nearest == null ? mob.getUUID() : nearest.getUUID());
        finish(visit, travel, outcome);
    }

    private static void vanish(UUID visit, Travel travel, Outcome outcome) {
        TRAVELS.remove(visit);
        HumanoidVisitors.depart((ServerLevel) travel.mob.level(), visit);
        finish(visit, travel, outcome);
    }

    /** 这一趟进出屋子的，让他的导航肯走关着的木门；原来会不会开门记下，完了还他。 */
    private static void useDoors(Travel travel) {
        if (travel.opens == null && travel.journey.indoors()) {
            travel.opens = travel.mob.getNavigation().getNodeEvaluator().canOpenDoors();
            travel.mob.getNavigation().setCanOpenDoors(true);
        }
    }

    private static void forgetDoors(Travel travel) {
        if (travel.opens != null) {
            shutDoors(travel, 0, Set.of());
            travel.mob.getNavigation().setCanOpenDoors(travel.opens);
            travel.opens = null;
        }
    }

    /** 走到门跟前推开，过去以后随手关上。本来就开着的不动；原版村民自己会抢先推开，所以门在下一步时就记下来。 */
    private static void passDoors(Travel travel) {
        Mob mob = travel.mob;
        Path path = mob.getNavigation().getPath();
        Set<BlockPos> ahead = new HashSet<>();
        if (travel.phase == Phase.WALKING && path != null && !path.isDone()) {
            int next = path.getNextNodeIndex();
            for (int i = next; i < Math.min(next + 2, path.getNodeCount()); i++) {
                BlockPos at = path.getNodePos(i);
                BlockState state = mob.level().getBlockState(at);
                if (!(state.getBlock() instanceof DoorBlock door) || !DoorBlock.isWoodenDoor(state)) {
                    continue;
                }
                ahead.add(at);
                if (!door.isOpen(state)) {
                    travel.opened.add(at);
                    if (i == next) {
                        door.setOpen(mob, mob.level(), state, at, true /* open */);
                    }
                }
            }
        }
        shutDoors(travel, THROUGH, ahead);
    }

    /** 关上自己过的门，ahead 里正要过的除外：人离门超过 clear 格、门口没有别人挡着才关。 */
    private static void shutDoors(Travel travel, double clear, Set<BlockPos> ahead) {
        Mob mob = travel.mob;
        travel.opened.removeIf(at -> {
            if (ahead.contains(at)) {
                return false;
            }
            if (!mob.level().isLoaded(at)) {
                return true;
            }
            BlockState state = mob.level().getBlockState(at);
            if (!(state.getBlock() instanceof DoorBlock door) || !door.isOpen(state)) {
                return true;
            }
            if (flat(mob, at) <= clear || !mob.level().getEntitiesOfClass(LivingEntity.class,
                    new AABB(at).expandTowards(0, 1, 0).inflate(-DOORWAY, 0, -DOORWAY), LivingEntity::isAlive).isEmpty()) {
                return false;
            }
            door.setOpen(mob, mob.level(), state, at, false /* open */);
            return true;
        });
    }

    private static void adoptOrphans(MinecraftServer server) {
        // 重进服或区块重新加载进来、却没有人认领的过路人：转成撤走，没人看见再消失。
        for (UUID id : List.copyOf(ORPHANS.keySet())) {
            ORPHANS.remove(id);
            if (TRAVELS.containsKey(id)) {
                continue;
            }
            CrisisRetreats.find(server, id).ifPresent(mob -> {
                if (CLAIMS.stream().anyMatch(owner -> owner.test(mob))) {
                    if (!TRAVELS.containsKey(id)) {
                        mob.removeTag(TRAVELLER_TAG);
                    }
                    return;
                }
                mob.removeTag(TRAVELLER_TAG);
                Player nearest = mob.level().getNearestPlayer(mob, -1);
                HumanoidVisitors.withdraw(mob, nearest == null ? mob.getUUID() : nearest.getUUID());
                LOGGER.info("没人认领的过路人 {} 转成撤走", id);
            });
        }
    }
}
