package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.core.TissueCapabilities;
import dev.kizuna.meridian.humanoid.server.EscapeConfig;
import dev.kizuna.meridian.humanoid.server.EscapeConfigLoader;
import dev.kizuna.meridian.humanoid.server.EscapeRules;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.technique.fabric.world.TechniqueAfflictions;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

/**
 * 开脉类人的脱困（第二刀）。只看「急」的：有对手或攻击目标，或刚挨了打；凡人档不脱困。
 * <ol>
 *     <li>坐在船、矿车（{@code #meridian_humanoid:escapable_vehicles}）里就下来；</li>
 *     <li>按实体编号错开每 check_interval_ticks 看一次：两次之间几乎没挪窝、原版导航又说走不通（没路、路到不了、卡住），
 *     连续 stuck.checks 次才算卡住。不自己寻路，只用原版导航的失败信号；判过没事的缓存 stuck.cache_ticks；</li>
 *     <li>卡住了先绕：朝目标左右各偏一个角度取一个点，各让原版导航试一次，通了就走，
 *     看不见目标时，走到之前不决策，免得大脑半路把它拉回对手那边；到了再朝目标走一次。同一处（绕路距离以内）只先绕一次，
 *     绕完还是过不去就算绕不过，不来回绕圈；</li>
 *     <li>绕不过就拆：自己被围住的拆出来，目标躲在屋里、院里的拆墙进去（用户 12-11 定），但目标高出 dig.breach_max_rise 格、
 *     或挡路的不在自己到目标的连线上，拆了也近不了，就只绕。dig.breach_to_target 关掉以后，
 *     只有自己被围住（各方向都走不出 {@link #ENCLOSED_RADIUS} 格）才拆，到不了目标的只绕。拆法：沿通往目标的直线找第一列挡路的，只拆这一列（最多 max_blocks_per_column 块）。按「硬度 × 每点硬度瓦数 ÷
 *     双臂爆发」算几下，一下一下挥手、方块裂纹往前走，拆完掉落；拆不了的照旧去绕。基岩这类拆不动的、{@code #meridian_humanoid:escape_protected}、
 *     带方块实体的、流体、目标脚下踩着的不拆；这一列有一块不能拆，整列不拆。</li>
 * </ol>
 * 和平难度、mobGriefing 关掉时不拆（照样下船、照样绕）。每只拆完一列歇 per_mob_cooldown_ticks；全服每 tick 最多开始
 * global_budget_per_tick 次拆块。被别的附属捆住的（带 {@link #RESTRAINED_TAG}，如囚禁附属的手铐、拴）不脱困。
 */
public final class HumanoidEscape {
    /** 被捆住（铐、拴）的生物带这个实体标签，脱困整个跳过。别的附属按这个约定打标签，本附属不依赖它们。 */
    public static final String RESTRAINED_TAG = "meridian.restrained";
    static final TagKey<EntityType<?>> VEHICLES = TagKey.create(Registries.ENTITY_TYPE,
            Identifier.fromNamespaceAndPath("meridian_humanoid", "escapable_vehicles"));
    static final TagKey<Block> PROTECTED = TagKey.create(Registries.BLOCK,
            Identifier.fromNamespaceAndPath("meridian_humanoid", "escape_protected"));
    private static final String ARM_MUSCLE_TAG = "human:arm_muscle";
    private static final double MOVE_SPEED = 1.0;
    private static final int PROGRESS_STAGES = 10;
    private static final double PROBE_STEP = 0.5;
    private static final double REACH = 3.0;
    /** 绕路落点取整到方块，会比绕路距离略远；这么多格以内还算同一处。 */
    private static final double DETOUR_SLACK = 1.5;
    /** 一趟绕路最多走这么久，走不到就交还大脑。 */
    private static final int DETOUR_MAX_TICKS = 100;
    /** 原版导航朝哪个方向都走不出这么多格，就是自己被围住了。卫道士的寻路范围只有 12 格，不能取更大。 */
    private static final double ENCLOSED_RADIUS = 8.0;
    private static final double ENCLOSED_PROBE = 10.0;
    private static final int ENCLOSED_DIRECTIONS = 8;
    private static final Map<UUID, Watch> WATCHES = new HashMap<>();
    private static EscapeConfig config;
    private static long budgetTick = Long.MIN_VALUE;
    private static int budgetUsed;
    private static final Stats STATS = new Stats();

    /** 每只在被考虑的生物的状态：上次检查的位置、连续失败次数、上次从哪里开始绕、正在绕的这一趟、缓存到哪一 tick、冷却到哪一 tick、正在拆的那一列。 */
    private static final class Watch {
        private Vec3 last;
        private int failures;
        private Vec3 detouredFrom;
        private Detour detour;
        private long quietUntil;
        private long cooldownUntil;
        private Dig dig;
    }

    /** 正在绕的这一趟：最晚到哪一 tick、出发时它的挨打时刻。 */
    private record Detour(long until, int hurtStamp) { }

    /** 正在拆的那一列：剩下的方块、当前这块要的总 tick、已经拆了多少 tick、开拆时它的挨打时刻。 */
    private static final class Dig {
        private final List<BlockPos> blocks;
        private int total;
        private int done;
        private final int hurtStamp;

        private Dig(List<BlockPos> blocks, int total, int hurtStamp) {
            this.blocks = blocks;
            this.total = total;
            this.hurtStamp = hurtStamp;
        }
    }

    /** 性能实测读：判断了几次、下船几次、绕了几次、开始拆几块、拆掉几块。 */
    public static final class Stats {
        private long checks;
        private long dismounts;
        private long detours;
        private long digsStarted;
        private long blocksBroken;

        public long checks() {
            return checks;
        }

        public long dismounts() {
            return dismounts;
        }

        public long detours() {
            return detours;
        }

        public long digsStarted() {
            return digsStarted;
        }

        public long blocksBroken() {
            return blocksBroken;
        }

        void reset() {
            checks = 0;
            dismounts = 0;
            detours = 0;
            digsStarted = 0;
            blocksBroken = 0;
        }
    }

    private HumanoidEscape() {
        // 状态按 UUID 存，服务端主线程读写。
    }

    static void initialize(Path configDirectory) {
        config = EscapeConfigLoader.load(configDirectory.resolve("meridian-humanoid-escape.toml"));
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> forget(entity.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            WATCHES.clear();
            STATS.reset();
        });
    }

    /** GameTest 用：换一份参数。 */
    static void configure(EscapeConfig next) {
        config = next;
    }

    static EscapeConfig config() {
        return config;
    }

    public static Stats stats() {
        return STATS;
    }

    static void forget(UUID mob) {
        WATCHES.remove(mob);
    }

    /**
     * 实体刻里调（大脑决策之前）。大部分 tick 只做一次取余就返回。返回 true 表示这一 tick 在拆块或绕路，
     * 调用方跳过大脑和原版 AI，免得被拉去别处。
     */
    public static boolean tick(Mob mob) {
        if (config == null || !(mob.level() instanceof ServerLevel level)) {
            return false;
        }
        Watch watch = WATCHES.get(mob.getUUID());
        if (watch != null && watch.dig != null) {
            continueDig(mob, level, watch);
            return watch.dig != null;
        }
        if (watch != null && watch.detour != null) {
            continueDetour(mob, level, watch);
            return watch.detour != null;
        }
        check(mob, level, watch);
        return digging(mob) || detouring(mob);
    }

    private static void check(Mob mob, ServerLevel level, Watch existing) {
        Watch watch = existing;
        long now = level.getServer().getTickCount();
        if (Math.floorMod(now + mob.getId(), config.checkIntervalTicks()) != 0) {
            return;
        }
        if (mob.entityTags().contains(RESTRAINED_TAG) || !HumanoidBrain.managed(mob)) {
            return;
        }
        Optional<LivingEntity> goal = goal(mob);
        if (goal.isEmpty()) {
            WATCHES.remove(mob.getUUID());
            return;
        }
        if (!opened(mob)) {
            return;
        }
        STATS.checks++;
        if (mob.isPassenger() && mob.getVehicle() != null && mob.getVehicle().getType().builtInRegistryHolder().is(VEHICLES)) {
            mob.stopRiding();
            STATS.dismounts++;
            return;
        }
        if (watch == null) {
            watch = new Watch();
            WATCHES.put(mob.getUUID(), watch);
        }
        if (now < watch.quietUntil) {
            return;
        }
        judge(mob, level, watch, goal.get(), now);
    }

    private static Optional<LivingEntity> goal(Mob mob) {
        // 急：有对手、有攻击目标、或刚挨了打；往谁那里去就按谁算。
        Optional<LivingEntity> opponent = HumanoidBrain.opponent(mob);
        if (opponent.isPresent()) {
            return opponent;
        }
        if (mob.getTarget() != null && mob.getTarget().isAlive()) {
            return Optional.of(mob.getTarget());
        }
        LivingEntity attacker = mob.getLastHurtByMob();
        if (attacker != null && attacker.isAlive()
                && mob.tickCount - mob.getLastHurtByMobTimestamp() <= config.recentHurtTicks()) {
            return Optional.of(attacker);
        }
        return Optional.empty();
    }

    private static boolean opened(Mob mob) {
        // 只读已提交的身体，不建身、不推进；没身体或凡人档不脱困。
        Optional<BodyMessages.BodySnapshot> body = VanillaDamageFabric.existingMobBody(mob);
        return body.isPresent() && HumanoidTier.of(body.get()) != HumanoidTier.MORTAL;
    }

    private static void judge(Mob mob, ServerLevel level, Watch watch, LivingEntity goal, long now) {
        Vec3 here = mob.position();
        Vec3 previous = watch.last;
        watch.last = here;
        // 够得着要看得见：隔着一堵墙贴在两格内也打不着，不能当成已经到了，不然贴墙站着永远不算卡住。
        if (reached(mob, goal) || previous == null
                || horizontal(here.subtract(previous)) >= config.stuckDistance()) {
            watch.failures = 0;
            return;
        }
        if (!blocked(mob, goal)) {
            // 站着不动是自己选的（远程拉开距离、守着），路是通的；缓存一阵不再问导航。
            watch.failures = 0;
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        watch.failures++;
        if (watch.failures < config.stuckChecks()) {
            return;
        }
        watch.failures = 0;
        if (HumanoidReach.holding(mob)) {
            // 对手在高处、上不去，已经退开守着：绕和拆都近不了他。
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        // 偏出去的点走得到，不等于过得去：同一处绕过一次还卡着，就看该不该拆，不然会一直绕圈。
        boolean detoured = watch.detouredFrom != null
                && horizontal(here.subtract(watch.detouredFrom)) <= config.detourDistance() + DETOUR_SLACK;
        if (!detoured && startDetour(mob, goal, watch, now)) {
            return;
        }
        if (now < watch.cooldownUntil) {
            // 刚拆完一列在歇：墙不止一层就在这里等着，别又绕开；下一个检查节拍再看。
            watch.failures = config.stuckChecks() - 1;
            return;
        }
        if (!mayDig(level)) {
            giveUpDig(mob, goal, watch, now, detoured);
            return;
        }
        List<BlockPos> column = column(mob, level, goal);
        if (column.isEmpty() || !(breachHelps(mob, goal, column) || enclosed(mob, goal))) {
            giveUpDig(mob, goal, watch, now, detoured);
            return;
        }
        if (!spendBudget(now)) {
            // 全服这一 tick 的拆块名额用完了，下一个检查节拍再试，不记缓存。
            watch.failures = config.stuckChecks() - 1;
            return;
        }
        OptionalInt ticks = ticksFor(mob, level, column.getFirst());
        if (ticks.isEmpty()) {
            giveUpDig(mob, goal, watch, now, detoured);
            return;
        }
        watch.dig = new Dig(new ArrayList<>(column), ticks.getAsInt(), mob.getLastHurtByMobTimestamp());
        watch.detour = null;
        mob.getNavigation().stop();
        STATS.digsStarted++;
    }

    private static boolean startDetour(Mob mob, LivingEntity goal, Watch watch, long now) {
        if (!detour(mob, goal)) {
            return false;
        }
        STATS.detours++;
        watch.detouredFrom = mob.position();
        // 看得见目标的（隔着坑射箭之类）不接管，大脑照常出手；看不见的才专心绕。
        watch.detour = mob.hasLineOfSight(goal) ? null
                : new Detour(now + DETOUR_MAX_TICKS, mob.getLastHurtByMobTimestamp());
        watch.quietUntil = now + config.stuckCacheTicks();
        return true;
    }

    private static void continueDetour(Mob mob, ServerLevel level, Watch watch) {
        // 大脑和原版 AI 这会儿都不跑，导航和移动要自己推进。
        Detour detour = watch.detour;
        long now = level.getServer().getTickCount();
        Optional<LivingEntity> goal = goal(mob);
        if (goal.isEmpty() || hurtAgain(mob, detour.hurtStamp()) || TechniqueAfflictions.immobilized(mob)
                || mob.entityTags().contains(RESTRAINED_TAG) || now > detour.until()
                || mob.distanceTo(goal.get()) <= config.closeEnough() || mob.hasLineOfSight(goal.get())) {
            watch.detour = null;
            mob.getNavigation().stop();
            return;
        }
        if (mob.getNavigation().isDone()) {
            // 到了：从这里再朝目标走一次，通了就过去；不通会走回离目标最近的地方，再卡住就轮到拆。
            watch.detour = null;
            watch.last = null;
            watch.failures = 0;
            watch.quietUntil = now + config.stuckCacheTicks();
            mob.getNavigation().moveTo(goal.get(), MOVE_SPEED);
            return;
        }
        mob.getNavigation().tick();
        mob.getMoveControl().tick();
        mob.getLookControl().tick();
        mob.getJumpControl().tick();
    }

    private static void giveUpDig(Mob mob, LivingEntity goal, Watch watch, long now, boolean detoured) {
        // 不该拆、或这会儿拆不了：刚才因为绕过而跳过了绕，就再绕一次；没绕过的上面已经试过、走不通。
        if (!detoured || !startDetour(mob, goal, watch, now)) {
            watch.quietUntil = now + config.stuckCacheTicks();
        }
    }

    private static boolean reached(Mob mob, LivingEntity goal) {
        return mob.distanceTo(goal) <= config.closeEnough() && mob.hasLineOfSight(goal);
    }

    private static boolean blocked(Mob mob, LivingEntity goal) {
        // 原版导航自己的信号：正走着一条到得了的路、没判卡住，就不算；否则让原版导航朝目标算一次，到不了才算。
        var navigation = mob.getNavigation();
        net.minecraft.world.level.pathfinder.Path current = navigation.getPath();
        if (current != null && !current.isDone() && current.canReach() && !navigation.isStuck()) {
            return false;
        }
        net.minecraft.world.level.pathfinder.Path probe = navigation.createPath(goal, 0);
        return probe == null || !probe.canReach();
    }

    private static boolean breachHelps(Mob mob, LivingEntity goal, List<BlockPos> column) {
        // 为了进去而拆，得拆开以后真的离目标更近：目标太高的拆了也上不去；挡路那一列不在自己到目标的连线上
        // （目标在下面很深的地方）的，拆的只是旁边的墙土。
        if (!config.breachToTarget()) {
            return false;
        }
        double rise = goal.getY() - mob.getY();
        double distance = horizontal(goal.position().subtract(mob.position()));
        if (rise > config.breachMaxRise() || distance == 0) {
            return false;
        }
        double along = horizontal(Vec3.atCenterOf(column.getFirst()).subtract(mob.position())) / distance;
        return Math.abs(Math.min(1, along) * rise) < Math.max(1, Mth.ceil(mob.getBbHeight()));
    }

    private static boolean enclosed(Mob mob, LivingEntity goal) {
        // 让原版导航往八个方向各走一次，看最远走得到哪里；有一个方向走得出去就不是被围。背着目标的方向先试，
        // 在屋外追人的多半一次就出结果。门、台阶、跳得下去的坎都按原版导航算。
        Vec3 away = mob.position().subtract(goal.position()).multiply(1, 0, 1).normalize();
        for (int index = 0; index < ENCLOSED_DIRECTIONS; index++) {
            Vec3 direction = away.yRot((float) (2 * Math.PI * index / ENCLOSED_DIRECTIONS));
            BlockPos spot = BlockPos.containing(mob.position().add(direction.scale(ENCLOSED_PROBE)));
            net.minecraft.world.level.pathfinder.Path path = mob.getNavigation().createPath(spot, 0);
            if (path == null || path.getEndNode() == null) {
                // 人在半空之类，导航这会儿不算路：说不准就不当被围，下次再看。
                return false;
            }
            Vec3 end = Vec3.atBottomCenterOf(path.getEndNode().asBlockPos());
            if (horizontal(end.subtract(mob.position())) >= ENCLOSED_RADIUS) {
                return false;
            }
        }
        return true;
    }

    private static double horizontal(Vec3 delta) {
        return Math.sqrt(delta.x * delta.x + delta.z * delta.z);
    }

    private static boolean detour(Mob mob, LivingEntity goal) {
        // 只试两条：朝目标方向左偏、右偏各一个点，原版导航能走到就走。
        Vec3 toward = goal.position().subtract(mob.position()).multiply(1, 0, 1);
        if (toward.lengthSqr() == 0) {
            return false;
        }
        Vec3 direction = toward.normalize();
        double angle = config.detourAngleDegrees() * Mth.DEG_TO_RAD;
        for (double sign : new double[] {1, -1}) {
            Vec3 turned = direction.yRot((float) (sign * angle)).scale(config.detourDistance());
            BlockPos spot = BlockPos.containing(mob.position().add(turned));
            net.minecraft.world.level.pathfinder.Path path = mob.getNavigation().createPath(spot, 0);
            if (path != null && path.canReach()) {
                mob.getNavigation().moveTo(path, MOVE_SPEED);
                return true;
            }
        }
        return false;
    }

    private static boolean mayDig(ServerLevel level) {
        return level.getDifficulty() != Difficulty.PEACEFUL && level.getGameRules().get(GameRules.MOB_GRIEFING);
    }

    private static boolean spendBudget(long now) {
        if (budgetTick != now) {
            budgetTick = now;
            budgetUsed = 0;
        }
        if (budgetUsed >= config.globalBudgetPerTick()) {
            return false;
        }
        budgetUsed++;
        return true;
    }

    /**
     * 沿脚下到目标的水平直线逐格往前看（最多 max_probe_blocks 格），第一列挡路的（身高范围内有碰撞箱的方块）就是要拆的。
     * 这一列有一块不能拆就整列放弃（返回空）；能拆的从上往下排，最多 max_blocks_per_column 块。
     */
    static List<BlockPos> column(Mob mob, ServerLevel level, LivingEntity goal) {
        Vec3 start = mob.position();
        Vec3 toward = goal.position().subtract(start).multiply(1, 0, 1);
        if (toward.lengthSqr() == 0) {
            return List.of();
        }
        Vec3 step = toward.normalize().scale(PROBE_STEP);
        int height = Math.max(1, Mth.ceil(mob.getBbHeight()));
        BlockPos feet = mob.blockPosition();
        Vec3 probe = start;
        for (int index = 0; index < config.maxProbeBlocks() / PROBE_STEP; index++) {
            probe = probe.add(step);
            BlockPos base = BlockPos.containing(probe.x, feet.getY(), probe.z);
            if (base.getX() == feet.getX() && base.getZ() == feet.getZ()) {
                continue;
            }
            var blockers = new ArrayList<BlockPos>();
            for (int dy = height - 1; dy >= 0; dy--) {
                BlockPos pos = base.above(dy);
                BlockState state = level.getBlockState(pos);
                if (!state.getCollisionShape(level, pos).isEmpty()) {
                    if (!breakable(level, pos, state) || underfoot(goal, pos)) {
                        return List.of();
                    }
                    blockers.add(pos);
                }
            }
            if (!blockers.isEmpty()) {
                return blockers.size() > config.maxBlocksPerColumn()
                        ? List.of() : List.copyOf(blockers);
            }
        }
        return List.of();
    }

    /** 目标正踩在这一列上：拆了它，自己只会钻到他脚底下。 */
    private static boolean underfoot(LivingEntity goal, BlockPos pos) {
        var box = goal.getBoundingBox();
        return pos.getY() < box.minY && pos.getX() < box.maxX && pos.getX() + 1 > box.minX
                && pos.getZ() < box.maxZ && pos.getZ() + 1 > box.minZ;
    }

    static boolean breakable(ServerLevel level, BlockPos pos, BlockState state) {
        return state.getDestroySpeed(level, pos) >= 0 && !state.is(PROTECTED) && !state.hasBlockEntity()
                && state.getFluidState().isEmpty();
    }

    private static OptionalInt ticksFor(Mob mob, ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        boolean rightTool = mob.getMainHandItem().getDestroySpeed(state) > 1.0F;
        OptionalInt swings = EscapeRules.swings(state.getDestroySpeed(level, pos), armWatts(mob), rightTool, config);
        return swings.isPresent() ? OptionalInt.of(EscapeRules.ticks(swings.getAsInt(), config)) : OptionalInt.empty();
    }

    /** 双臂肌肉（{@code human:arm_muscle} 标签）不算疲劳的爆发合计；读已提交的身体。 */
    static double armWatts(Mob mob) {
        Optional<BodyMessages.BodySnapshot> message = VanillaDamageFabric.existingMobBody(mob);
        if (message.isEmpty() || message.get().getVitality().getDead()) {
            return 0;
        }
        BodySnapshot body = BodyProtobuf.fromMessage(message.get());
        var fatigue = new HashMap<String, Double>();
        for (var state : body.tissueStates()) {
            fatigue.put(state.id().value(), state.fatigue());
        }
        double total = 0;
        for (var tissue : body.structure().tissues()) {
            if (tissue.tags().stream().noneMatch(tag -> tag.value().equals(ARM_MUSCLE_TAG))) {
                continue;
            }
            double remaining = 1 - fatigue.getOrDefault(tissue.id().value(), 0.0) / tissue.fatigueCapacity();
            if (remaining > 0) {
                total += TissueCapabilities.available(body, tissue.id()).burstWatts() / remaining;
            }
        }
        return total;
    }

    private static void continueDig(Mob mob, ServerLevel level, Watch watch) {
        // 目标没了、又挨了打、被定身、被捆住、走开了、或者这块已经没了：收手。
        Dig dig = watch.dig;
        BlockPos pos = dig.blocks.getFirst();
        Optional<LivingEntity> goal = goal(mob);
        BlockState state = level.getBlockState(pos);
        if (goal.isEmpty() || hurtAgain(mob, dig.hurtStamp) || !mayDig(level)
                || TechniqueAfflictions.immobilized(mob)
                || mob.entityTags().contains(RESTRAINED_TAG)
                || mob.position().distanceTo(Vec3.atCenterOf(pos)) > REACH
                || state.getCollisionShape(level, pos).isEmpty()) {
            stopDig(level, mob, watch);
            return;
        }
        mob.getNavigation().stop();
        // 原版 AI 这会儿不跑，转头要自己推进；脚下停住，身子跟着头转向要拆的那块。
        mob.getLookControl().setLookAt(Vec3.atCenterOf(pos));
        mob.getLookControl().tick();
        mob.setYRot(mob.getYHeadRot());
        mob.setXxa(0);
        mob.setZza(0);
        dig.done++;
        if (dig.done % config.swingTicks() == 1 || config.swingTicks() == 1) {
            mob.swing(InteractionHand.MAIN_HAND);
        }
        level.destroyBlockProgress(mob.getId(), pos, Math.min(PROGRESS_STAGES - 1, dig.done * PROGRESS_STAGES / dig.total));
        if (dig.done < dig.total) {
            return;
        }
        level.destroyBlockProgress(mob.getId(), pos, -1);
        if (breakable(level, pos, state)) {
            level.destroyBlock(pos, true /* drop */, mob);
            STATS.blocksBroken++;
        }
        dig.blocks.removeFirst();
        long now = level.getServer().getTickCount();
        watch.cooldownUntil = now + config.perMobCooldownTicks();
        if (dig.blocks.isEmpty()) {
            watch.dig = null;
            return;
        }
        OptionalInt next = ticksFor(mob, level, dig.blocks.getFirst());
        if (next.isEmpty()) {
            watch.dig = null;
            return;
        }
        dig.total = next.getAsInt();
        dig.done = 0;
    }

    private static boolean hurtAgain(Mob mob, int stamp) {
        // 原版挨打 100 tick 后清掉攻击者时，会把挨打时刻改写成当前 tick；攻击者为空就是清掉，不是又挨了打。
        return mob.getLastHurtByMob() != null && mob.getLastHurtByMobTimestamp() != stamp;
    }

    private static void stopDig(ServerLevel level, Mob mob, Watch watch) {
        level.destroyBlockProgress(mob.getId(), watch.dig.blocks.getFirst(), -1);
        watch.dig = null;
    }

    /** GameTest 用：不管节拍和缓存，立刻按规则看一次这只（卡住仍要连续 stuck.checks 次）。 */
    static void checkNow(Mob mob) {
        if (!(mob.level() instanceof ServerLevel level) || mob.entityTags().contains(RESTRAINED_TAG)
                || !HumanoidBrain.managed(mob)) {
            return;
        }
        Optional<LivingEntity> goal = goal(mob);
        if (goal.isEmpty() || !opened(mob)) {
            return;
        }
        STATS.checks++;
        if (mob.isPassenger() && mob.getVehicle() != null && mob.getVehicle().getType().builtInRegistryHolder().is(VEHICLES)) {
            mob.stopRiding();
            STATS.dismounts++;
            return;
        }
        Watch watch = WATCHES.computeIfAbsent(mob.getUUID(), ignored -> new Watch());
        watch.quietUntil = 0;
        judge(mob, level, watch, goal.get(), level.getServer().getTickCount());
    }

    /** GameTest 用：同批测试在同一 tick 起步，各自开测前把这一 tick 的全服名额清零。 */
    static void resetBudget() {
        budgetTick = Long.MIN_VALUE;
        budgetUsed = 0;
    }

    /** 这只是不是正在绕路；GameTest 也用。 */
    static boolean detouring(Mob mob) {
        Watch watch = WATCHES.get(mob.getUUID());
        return watch != null && watch.detour != null;
    }

    /** GameTest 用：正在拆的那一块；没在拆就是空。 */
    static Optional<BlockPos> digTarget(Mob mob) {
        Watch watch = WATCHES.get(mob.getUUID());
        return watch == null || watch.dig == null ? Optional.empty() : Optional.of(watch.dig.blocks.getFirst());
    }

    /** GameTest 用：这只是不是正在拆。 */
    static boolean digging(Mob mob) {
        Watch watch = WATCHES.get(mob.getUUID());
        return watch != null && watch.dig != null;
    }
}
