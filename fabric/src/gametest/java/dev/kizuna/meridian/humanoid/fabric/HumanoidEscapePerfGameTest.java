package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.EscapeConfig;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 性能基准，不是回归用例：100 只类人（一半有目标；有目标的里三成自己关在石室里，三成自己走得动、目标关在石室里，
 * 后一批量的是绕路和拆墙进屋），脱困开、关交替各量几段，
 * 比服务端每 tick 的耗时。只在 -PreproMode=escape-perf 下单独运行，结果写到运行目录的 perf-escape.txt。
 * 开关交替（关、开、关、开……）是为了让拆墙、走位造成的世界变化对两边一样摊开，不让先后顺序偏向哪一边。
 */
public final class HumanoidEscapePerfGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid_perf");
    private static final String FIELD = "meridian_humanoid_test:open_field";
    private static final String OUTPUT = "perf-escape.txt";
    private static final int GRID = 10;
    private static final int SPACING = 4;
    private static final int MARGIN = 2;
    private static final int EDGE = MARGIN * 2 + (GRID - 1) * SPACING + 2;
    /** 有目标的 50 只里，每 10 只关 3 只进石室：三成。 */
    private static final int WALLED_PER_TEN = 3;
    /** 接着的 3 只自己在外面，目标关进石室：默认绕一次再拆墙进去。 */
    private static final int FOE_WALLED_PER_TEN = 3;
    private static final int IDLE_TICKS = 40;
    private static final int WARMUP_TICKS = 100;
    private static final int PHASE_TICKS = 200;
    private static final int PHASES = 6;
    private static final int TIMEOUT = IDLE_TICKS + WARMUP_TICKS + PHASE_TICKS * PHASES + 60;
    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private static boolean listening;
    private static long tickStartedNanos;
    private static long lastTickNanos;

    @GameTest(maxTicks = TIMEOUT, structure = FIELD)
    public void hundredHumanoidsEscapeOnOff(GameTestHelper context) {
        listen();
        floor(context);
        new Run(context).tick();
    }

    private static void listen() {
        if (listening) {
            return;
        }
        listening = true;
        ServerTickEvents.START_SERVER_TICK.register(server -> tickStartedNanos = System.nanoTime());
        ServerTickEvents.END_SERVER_TICK.register(server -> lastTickNanos = System.nanoTime() - tickStartedNanos);
    }

    private static void floor(GameTestHelper context) {
        for (int x = 0; x <= EDGE; x++) {
            for (int z = 0; z <= EDGE; z++) {
                context.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
        }
    }

    private static void cell(GameTestHelper context, BlockPos center) {
        // 一格见方、两格高、封顶的石室，和回归用例同样的关法。
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) {
                    context.setBlock(center.offset(dx, 0, dz), Blocks.STONE);
                    context.setBlock(center.offset(dx, 1, dz), Blocks.STONE);
                }
                context.setBlock(center.offset(dx, 2, dz), Blocks.STONE);
            }
        }
    }

    private static List<Mob> spawnAll(GameTestHelper context, List<Mob> foes, List<Mob> hunterList) {
        // 10×10 网格；偶数行有目标（50 只），奇数行没有（50 只）。目标是网格外侧站着不动、打不死的凡人，
        // 不算在 100 只里，免得混战把人数打掉、前后几段没法比。
        var mobs = new ArrayList<Mob>();
        int hunters = 0;
        for (int row = 0; row < GRID; row++) {
            for (int column = 0; column < GRID; column++) {
                BlockPos spot = new BlockPos(MARGIN + column * SPACING, 1, MARGIN + row * SPACING);
                boolean hunting = row % 2 == 0;
                EntityType<? extends Mob> type = EntityTypes.PILLAGER;
                if (column % 2 == 1) {
                    type = EntityTypes.VINDICATOR;
                }
                int turn = hunters % 10;
                if (hunting) {
                    hunters++;
                }
                if (hunting && turn < WALLED_PER_TEN) {
                    cell(context, spot);
                }
                if (hunting && turn >= WALLED_PER_TEN && turn < WALLED_PER_TEN + FOE_WALLED_PER_TEN) {
                    cell(context, spot.offset(2, 0, 2));
                }
                Mob mob = spawn(context, type, HumanoidTier.TRUE_QI, "mob-" + row + "-" + column, spot);
                if (hunting) {
                    Mob foe = foe(context, "foe-" + row + "-" + column, spot.offset(2, 0, 2));
                    mob.setTarget(foe);
                    foes.add(foe);
                    hunterList.add(mob);
                }
                mobs.add(mob);
            }
        }
        return mobs;
    }

    private static Mob foe(GameTestHelper context, String name, BlockPos relative) {
        // 目标是站着不动的凡人村民。不能设 invulnerable：26.2 的 Mob.getTarget() 过 asValidTarget → canAttack，
        // 打不死的目标在 getTarget() 里直接读成 null，脱困一次判定都进不去（前三轮 checks=0 的原因）。
        // 改给满级抗性；真被打死了由 reaim() 在原处补一只（计 respawns）。
        Mob foe = spawn(context, EntityTypes.VILLAGER, HumanoidTier.MORTAL, name, relative);
        foe.setNoAi(true);
        foe.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, MobEffectInstance.INFINITE_DURATION, 4, false, false));
        return foe;
    }

    private static <T extends Mob> T spawn(GameTestHelper context, EntityType<T> type, HumanoidTier tier,
                                          String name, BlockPos relative) {
        // UUID 和随机种子固定，前后两轮是同一批身体。
        T mob = type.create(context.getLevel(), EntitySpawnReason.COMMAND);
        UUID id = UUID.nameUUIDFromBytes(("escape-perf/" + name).getBytes(StandardCharsets.UTF_8));
        mob.setUUID(id);
        mob.getRandom().setSeed(id.getMostSignificantBits());
        Vec3 position = Vec3.atBottomCenterOf(context.absolutePos(relative));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, tier);
        context.assertTrue(context.getLevel().addFreshEntity(mob), "基准实体未加入世界：" + name);
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }

    /** 一段连续 tick 的统计。 */
    private static final class Bucket {
        private final String label;
        private final long[] nanos;
        private int ticks;
        private long checks;
        private String gates = "";
        private long detours;
        private long digs;
        private long broken;

        private Bucket(String label, int capacity) {
            this.label = label;
            nanos = new long[capacity];
        }

        private void add(long tickNanos) {
            nanos[ticks++] = tickNanos;
        }

        private void merge(Bucket other) {
            for (int index = 0; index < other.ticks; index++) {
                add(other.nanos[index]);
            }
            checks += other.checks;
            detours += other.detours;
            digs += other.digs;
            broken += other.broken;
        }

        private String describe() {
            long[] sorted = Arrays.copyOf(nanos, ticks);
            Arrays.sort(sorted);
            double mean = Arrays.stream(sorted).average().orElse(0) / NANOS_PER_MILLI;
            double median = sorted[ticks / 2] / NANOS_PER_MILLI;
            double high = sorted[Math.min(ticks - 1, ticks * 95 / 100)] / NANOS_PER_MILLI;
            double worst = sorted[ticks - 1] / NANOS_PER_MILLI;
            return String.format(Locale.ROOT,
                    "%s ticks=%d mean_ms=%.3f median_ms=%.3f p95_ms=%.3f max_ms=%.3f checks=%d detours=%d digs_started=%d blocks_broken=%d",
                    label, ticks, mean, median, high, worst, checks, detours, digs, broken) + (gates.isEmpty() ? "" : " " + gates);
        }
    }

    private static final class Run {
        private final GameTestHelper context;
        private final EscapeConfig enabled = HumanoidEscape.config();
        private final Bucket idle = new Bucket("idle", IDLE_TICKS);
        private final List<Bucket> phases = new ArrayList<>();
        private List<Mob> mobs = List.of();
        private final List<Mob> foes = new ArrayList<>();
        private long reaims;
        private long respawns;
        private long respawnsAtStart;
        private long reaimsAtStart;
        private final List<Mob> hunters = new ArrayList<>();
        private int ticks;
        private long checksAtStart;
        private long detoursAtStart;
        private long digsAtStart;
        private long brokenAtStart;

        private Run(GameTestHelper context) {
            this.context = context;
        }

        private void tick() {
            try {
                step();
            } catch (Throwable failure) {
                HumanoidEscape.configure(enabled);
                throw failure;
            }
        }

        private void step() {
            // 每次回调记上一个完整服务端 tick；先量空场，放实体后关着脱困热身，再开关交替。第一个 tick 不记。
            int firstPhase = IDLE_TICKS + 1 + WARMUP_TICKS;
            if (ticks > 1 && ticks <= IDLE_TICKS) {
                idle.add(lastTickNanos);
            } else if (ticks > firstPhase) {
                phases.getLast().add(lastTickNanos);
            }
            if (ticks == IDLE_TICKS) {
                HumanoidEscape.configure(null);
                mobs = spawnAll(context, foes, hunters);
            }
            int sincePhases = ticks - firstPhase;
            if (sincePhases >= 0 && sincePhases % PHASE_TICKS == 0) {
                closePhase();
                if (sincePhases / PHASE_TICKS == PHASES) {
                    finish();
                    return;
                }
                openPhase(sincePhases / PHASE_TICKS);
            }
            reaim();
            ticks++;
            context.runAfterDelay(1, this::tick);
        }

        private void reaim() {
            // 目标死了就在原处补一只，再把丢了目标的指回去；开关两边多出的开销一样。
            for (int hunter = 0; hunter < hunters.size(); hunter++) {
                Mob mob = hunters.get(hunter);
                Mob old = foes.get(hunter);
                if (!old.isAlive()) {
                    respawns++;
                    BlockPos at = context.relativePos(old.blockPosition());
                    foes.set(hunter, foe(context, "foe-" + hunter + "-r" + respawns, at));
                }
                if (mob.isAlive() && mob.getTarget() != foes.get(hunter)) {
                    mob.setTarget(foes.get(hunter));
                    reaims++;
                }
            }
        }

        private void openPhase(int index) {
            boolean on = index % 2 == 1;
            HumanoidEscape.configure(on ? enabled : null);
            HumanoidEscape.resetBudget();
            // 每段开头把目标重新指一遍（hunters 与 foes 一一对应），两边比的都是「有目标」的同一批。
            for (int hunter = 0; hunter < hunters.size(); hunter++) {
                if (hunters.get(hunter).isAlive()) {
                    hunters.get(hunter).setTarget(foes.get(hunter));
                }
            }
            phases.add(new Bucket((on ? "on-" : "off-") + index, PHASE_TICKS));
            checksAtStart = HumanoidEscape.stats().checks();
            detoursAtStart = HumanoidEscape.stats().detours();
            reaimsAtStart = reaims;
            respawnsAtStart = respawns;
            digsAtStart = HumanoidEscape.stats().digsStarted();
            brokenAtStart = HumanoidEscape.stats().blocksBroken();
        }

        private void closePhase() {
            if (phases.isEmpty()) {
                return;
            }
            Bucket phase = phases.getLast();
            phase.checks = HumanoidEscape.stats().checks() - checksAtStart;
            phase.detours = HumanoidEscape.stats().detours() - detoursAtStart;
            phase.digs = HumanoidEscape.stats().digsStarted() - digsAtStart;
            phase.broken = HumanoidEscape.stats().blocksBroken() - brokenAtStart;
            // 门槛诊断：段末还盯着目标的、受大脑接管的、身体在凡人档以上的各有几只。
            long targeting = hunters.stream().filter(mob -> mob.getTarget() != null && mob.getTarget().isAlive()).count();
            long managed = hunters.stream().filter(HumanoidBrain::managed).count();
            long opened = hunters.stream().filter(mob -> VanillaDamageFabric.existingMobBody(mob)
                    .map(body -> HumanoidTier.of(body) != HumanoidTier.MORTAL).orElse(false)).count();
            phase.gates = "reaims=" + (reaims - reaimsAtStart) + " respawns=" + (respawns - respawnsAtStart) + " targeting=" + targeting + " managed=" + managed + " opened=" + opened + "/" + hunters.size();
        }

        private void finish() {
            HumanoidEscape.configure(enabled);
            Bucket off = new Bucket("off-all", PHASE_TICKS * PHASES);
            Bucket on = new Bucket("on-all", PHASE_TICKS * PHASES);
            phases.forEach(phase -> (phase.label.startsWith("on-") ? on : off).merge(phase));
            var lines = new ArrayList<String>();
            lines.add(idle.describe());
            phases.forEach(phase -> lines.add(phase.describe()));
            lines.add(off.describe());
            lines.add(on.describe());
            lines.add("alive=" + mobs.stream().filter(Mob::isAlive).count() + "/" + mobs.size());
            lines.forEach(line -> LOGGER.info("escape-perf {}", line));
            try {
                Files.write(Path.of(OUTPUT), lines, StandardCharsets.UTF_8);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            context.assertTrue(on.checks > 0, "开着脱困的几段一次判定都没有，基准没量到脱困");
            context.assertTrue(on.detours > 0, "开着脱困的几段一次都没绕，基准没量到绕路");
            mobs.forEach(Mob::discard);
            foes.forEach(Mob::discard);
            context.succeed();
        }
    }
}
