package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.core.TissueCapabilities;
import dev.kizuna.meridian.humanoid.server.EscapeConfig;
import dev.kizuna.meridian.humanoid.server.EscapeConfigLoader;
import dev.kizuna.meridian.humanoid.server.EscapeRules;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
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
 *     <li>卡住了先绕：朝目标左右各偏一个角度取一个点，各让原版导航试一次，通了就走；</li>
 *     <li>绕不过就拆：沿通往目标的直线找第一列挡路的，只拆这一列（最多 max_blocks_per_column 块）。按「硬度 × 每点硬度瓦数 ÷
 *     双臂爆发」算几下，一下一下挥手、方块裂纹往前走，拆完掉落。基岩这类拆不动的、{@code #meridian_humanoid:escape_protected}、
 *     带方块实体的、流体不拆；这一列有一块不能拆，整列不拆。</li>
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
    private static final Map<UUID, Watch> WATCHES = new HashMap<>();
    private static EscapeConfig config;
    private static long budgetTick = Long.MIN_VALUE;
    private static int budgetUsed;
    private static final Stats STATS = new Stats();

    /** 每只在被考虑的生物的状态：上次检查的位置、连续失败次数、缓存到哪一 tick、冷却到哪一 tick、正在拆的那一列。 */
    private static final class Watch {
        private Vec3 last;
        private int failures;
        private long quietUntil;
        private long cooldownUntil;
        private Dig dig;
    }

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
     * 实体刻里调（大脑决策之前）。大部分 tick 只做一次取余就返回。返回 true 表示这一 tick 在拆块，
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
        check(mob, level, watch);
        return digging(mob);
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
        if (mob.distanceTo(goal) <= config.closeEnough() || previous == null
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
        if (detour(mob, goal)) {
            STATS.detours++;
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        if (now < watch.cooldownUntil || !mayDig(level)) {
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        List<BlockPos> column = column(mob, level, goal);
        if (column.isEmpty()) {
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        if (!spendBudget(now)) {
            // 全服这一 tick 的拆块名额用完了，下一个检查节拍再试，不记缓存。
            watch.failures = config.stuckChecks() - 1;
            return;
        }
        OptionalInt ticks = ticksFor(mob, level, column.getFirst());
        if (ticks.isEmpty()) {
            watch.quietUntil = now + config.stuckCacheTicks();
            return;
        }
        watch.dig = new Dig(new ArrayList<>(column), ticks.getAsInt(), mob.getLastHurtByMobTimestamp());
        mob.getNavigation().stop();
        STATS.digsStarted++;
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
                    if (!breakable(level, pos, state)) {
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
        // 目标没了、又挨了打、被捆住、走开了、或者这块已经没了：收手。
        Dig dig = watch.dig;
        BlockPos pos = dig.blocks.getFirst();
        Optional<LivingEntity> goal = goal(mob);
        BlockState state = level.getBlockState(pos);
        if (goal.isEmpty() || mob.getLastHurtByMobTimestamp() != dig.hurtStamp || !mayDig(level)
                || mob.entityTags().contains(RESTRAINED_TAG)
                || mob.position().distanceTo(Vec3.atCenterOf(pos)) > REACH
                || state.getCollisionShape(level, pos).isEmpty()) {
            stopDig(level, mob, watch);
            return;
        }
        mob.getNavigation().stop();
        mob.getLookControl().setLookAt(Vec3.atCenterOf(pos));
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

    /** GameTest 用：这只是不是正在拆。 */
    static boolean digging(Mob mob) {
        Watch watch = WATCHES.get(mob.getUUID());
        return watch != null && watch.dig != null;
    }
}
