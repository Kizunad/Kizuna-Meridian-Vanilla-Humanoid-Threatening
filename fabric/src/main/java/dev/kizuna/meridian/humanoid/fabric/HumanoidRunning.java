package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.Anatomy;
import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.core.TissueCapabilities;
import dev.kizuna.meridian.human.server.HumanContent;
import dev.kizuna.meridian.protocol.AddonProtobuf;
import dev.kizuna.meridian.protocol.MeridianProtocol;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.protocol.pb.MeridianMessages;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 类人放开了跑有多快：按这个人自己的腿算，不写死倍率；逃命的一路扣腿上的体力，越跑越慢。
 * <p>
 * 速度 = {@link #ORDINARY} ×（{@link #SPENT_SHARE} +（1 − {@link #SPENT_SHARE}）× 腿力比）。腿力比是腿部肌肉的爆发和耐力
 * 各自对正式人体模板的比，取平均：练过的大于 1，跑累了往 0 掉，封顶 {@link #STRONGEST}。
 * 伤势不进腿力比：伤腿由 Healing 按同一身体压在移动属性上，药力、定身由 {@link HumanoidTempo} 等压在同一属性上，
 * 这里的倍率只按属性基值折算，那些照样让他慢下来，也不会算两遍。
 */
final class HumanoidRunning {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/running");
    /** 没练过、没累着的常人每秒跑几格：玩家疾跑是 5.6。 */
    static final double ORDINARY = 5.8;
    /** 腿上体力跑空以后还剩几成速度。 */
    static final double SPENT_SHARE = 0.5;
    /** 腿力比最多算到这么多。 */
    static final double STRONGEST = 2;
    /** 逃命是拼尽全力：没练过的腿这么多秒把耐力用完（玩家疾跑是 75 秒）；边跑边恢复，实际跑不到全空。 */
    static final double SPENT_AFTER_SECONDS = 30;
    /**
     * 平地上每秒走的格数 = 这个数 ×（导航倍率 × 移动属性）²。原版生物的速度既当输入大小又当加速度，所以是平方：
     * 输入每刻乘 0.98，普通方块上每刻留下 0.6 × 0.91 的速度，稳定后每刻 0.98 / (1 − 0.546) 倍，一秒 20 刻。
     */
    static final double BLOCKS_PER_SPEED_SQUARED = 20 * 0.98 / (1 - 0.6 * 0.91);
    private static final int TICKS_PER_SECOND = 20;
    /** 一秒里挪动不到这么远（格）的没在跑（站着、被堵住），不扣体力。 */
    private static final double MOVED = 1;
    private static final Map<Mob, Flight> FLIGHTS = new WeakHashMap<>();
    private static Reference reference;

    /** 逃命的人：上一次来问速度是哪一刻，上一次扣体力时站在哪。 */
    private static final class Flight {
        private int asked;
        private Vec3 at;
    }

    /** 正式人体模板里腿部肌肉的爆发、耐力合计。 */
    private record Reference(double watts, double joules) { }

    private HumanoidRunning() {
        // 速度是身体的纯函数；只记谁在逃，服务端主线程读写。
    }

    /** 放开了跑的导航倍率，不记体力：追人、冲上去打用。 */
    static double pace(Mob mob) {
        if (HumanoidSpeciesHooks.claimed(mob).isEmpty()) {
            // 没有人体的（狼这类跟着人来的）照原版倍率。
            return 1;
        }
        double base = mob.getAttributeBaseValue(Attributes.MOVEMENT_SPEED);
        return base > 0 ? Math.sqrt(blocksPerSecond(legRatio(mob)) / BLOCKS_PER_SPEED_SQUARED) / base : 1;
    }

    /** 逃命的导航倍率；从这一刻起按秒扣腿上的体力，一秒多没再来问就算不逃了。 */
    static double flee(Mob mob) {
        var flight = FLIGHTS.computeIfAbsent(mob, key -> new Flight());
        flight.asked = mob.level().getServer().getTickCount();
        return pace(mob);
    }

    /** 公式本身。 */
    static double blocksPerSecond(double legRatio) {
        double legs = Double.isFinite(legRatio) ? Math.clamp(legRatio, 0, STRONGEST) : 1;
        return ORDINARY * (SPENT_SHARE + (1 - SPENT_SHARE) * legs);
    }

    private static double legRatio(Mob mob) {
        // 还没有身体的（刚现身、还没人查过）按常人；逃起来第一次扣体力时会建身。
        var state = ((HumanoidEntityAccess) mob).meridian$humanoidBody();
        return state == null ? 1 : legRatio(state.currentBody());
    }

    /** 这具身体的腿力比：含成长、曲线、疲劳，不含伤势；没有腿部肌肉的构型按常人。 */
    static double legRatio(BodySnapshot body) {
        double watts = 0;
        double joules = 0;
        var legs = legs(body);
        if (legs.isEmpty()) {
            return 1;
        }
        for (var muscle : legs) {
            double health = HumanoidFighters.healthRatio(body, muscle);
            if (health > 0) {
                var available = TissueCapabilities.available(body, muscle.id());
                watts += available.burstWatts() / health;
                joules += available.enduranceJoules() / health;
            }
        }
        var ordinary = reference();
        return (watts / ordinary.watts() + joules / ordinary.joules()) / 2;
    }

    static void tick(MinecraftServer server) {
        // 每秒结一次：这一秒真跑动了的扣体力，不再逃的放掉。
        int now = server.getTickCount();
        if (now % TICKS_PER_SECOND != 0) {
            return;
        }
        FLIGHTS.entrySet().removeIf(entry -> !entry.getKey().isAlive() || entry.getKey().isRemoved()
                || now - entry.getValue().asked > TICKS_PER_SECOND + 1);
        for (var entry : List.copyOf(FLIGHTS.entrySet())) {
            Mob mob = entry.getKey();
            Vec3 before = entry.getValue().at;
            entry.getValue().at = mob.position();
            if (before != null && mob.position().subtract(before).horizontalDistance() >= MOVED && !mob.isPassenger()) {
                tire(mob);
            }
        }
    }

    /** 扣跑一秒的体力。 */
    static void tire(Mob mob) {
        var species = HumanoidSpeciesHooks.claimed(mob);
        if (species.isEmpty() || !HumanoidFabric.isReady() || !HumanoidHealthHost.bodyUsable(mob)) {
            return;
        }
        try {
            var now = HumanoidFabric.now();
            var state = HumanoidHealthHost.bodyState(mob, species.get(), now);
            HumanoidFabric.enqueueRelease(mob, state.settle(now));
            var body = state.currentBody();
            var work = work(body);
            if (body.vitality().dead() || work.getLoadsCount() == 0) {
                return;
            }
            var command = MeridianMessages.BodyCommand.newBuilder()
                    .setBodyId(body.id().value())
                    .setExpectedRevision(body.revision())
                    .setExertTissues(work);
            state.exert(MeridianMessages.RequestEnvelope.newBuilder()
                    .setProtocolVersion(MeridianProtocol.VERSION)
                    .setRequestId(UUID.randomUUID().toString())
                    .setBodyCommand(command)
                    .build(), now);
        } catch (HumanoidBodyState.HumanoidHealthFailure | HumanoidEnvironmentClient.Unavailable skipped) {
            // 腿正被别的动作占着、区域服务这一刻不可用：这一秒不扣，照跑。
            LOGGER.debug("逃跑的 {} 这一秒没扣体力：{}", mob.getUUID(), skipped.getMessage());
        } catch (RuntimeException failure) {
            // 存档身体恢复不了（时钟域不符、快照损坏）：只记录，不让一个人拖垮整个服务器 tick。
            FLIGHTS.remove(mob);
            HumanoidFabric.report(mob, failure);
        }
    }

    /** 跑一秒腿上各块肌肉做多少功：按模板耐力定，练过的同样的功占比更小；不超过它此刻的爆发和余下的耐力。 */
    private static MeridianMessages.ExertTissues work(BodySnapshot body) {
        var loads = MeridianMessages.ExertTissues.newBuilder();
        for (var muscle : legs(body)) {
            var available = TissueCapabilities.available(body, muscle.id());
            double watts = Math.min(muscle.capacity().enduranceJoules() / SPENT_AFTER_SECONDS,
                    Math.min(available.burstWatts(), available.enduranceJoules()));
            if (watts > 0) {
                loads.addLoads(MeridianMessages.ExertTissue.newBuilder()
                        .setTissueId(muscle.id().value())
                        .setForceNewtons(0)
                        .setPowerWatts(watts)
                        .setDurationSeconds(1));
            }
        }
        return loads.build();
    }

    static void clear() {
        FLIGHTS.clear();
    }

    private static List<Anatomy.TissueDefinition> legs(BodySnapshot body) {
        var legs = new ArrayList<Anatomy.TissueDefinition>();
        for (var tissue : body.structure().tissues()) {
            if (tissue.tags().stream().anyMatch(tag -> tag.value().equals(HumanoidFighters.LEG_MUSCLE))) {
                legs.add(tissue);
            }
        }
        return legs;
    }

    private static synchronized Reference reference() {
        if (reference == null) {
            var legs = AddonProtobuf.decodeBundle(HumanContent.payload()).getTemplates(0).getStructure()
                    .getTissuesList().stream()
                    .filter(tissue -> tissue.getTagsList().contains(HumanoidFighters.LEG_MUSCLE))
                    .map(BodyMessages.TissueDefinition::getCapacity).toList();
            var found = new Reference(legs.stream().mapToDouble(BodyMessages.TissueCapacity::getBurstWatts).sum(),
                    legs.stream().mapToDouble(BodyMessages.TissueCapacity::getEnduranceJoules).sum());
            if (!(found.watts() > 0) || !(found.joules() > 0)) {
                throw new IllegalStateException("人体模板里没有带爆发和耐力的腿部肌肉");
            }
            reference = found;
        }
        return reference;
    }
}
