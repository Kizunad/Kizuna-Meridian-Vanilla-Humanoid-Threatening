package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.protocol.ActivityHostProtobuf;
import dev.kizuna.meridian.protocol.HealthHostProtobuf;
import dev.kizuna.meridian.protocol.MeridianProtocol;
import dev.kizuna.meridian.protocol.pb.ActivityHostMessages.ActivityHostRequest;
import dev.kizuna.meridian.protocol.pb.ActivityMessages.BodyActivity;
import dev.kizuna.meridian.protocol.pb.BodyMessages.BodySnapshot;
import dev.kizuna.meridian.protocol.pb.HealthHostMessages.HealthHostRequest;
import dev.kizuna.meridian.protocol.pb.HealthHostMessages.HealthHostResponse;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.BodyCommand;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.FailureCode;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.RequestEnvelope;
import dev.kizuna.meridian.server.BodyHealthHost;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;

/** 招敌读玩家身体、活动宿主先读身体：改走进程内 inspect 后，同一刻和原来走字节读到的一样；顺带量每次多少毫秒。 */
public final class HumanoidInspectGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid_test");
    private static final int BENCH_READS = 40;

    @GameTest(maxTicks = 200)
    public void crisisReadMatchesTheOldByteRead(GameTestHelper context) {
        var testPlayer = CrisisTestPlayer.create(context);
        ServerPlayer player = testPlayer.player();
        var bodies = new CrisisBodies();
        context.startSequence()
                .thenWaitUntil(() -> context.assertTrue(byteRead(player).isPresent(), "玩家身体还没建好"))
                .thenExecute(() -> {
                    // 同一刻先旧后新、再新后旧，两次都得逐字段相同。
                    Optional<BodySnapshot> old = byteRead(player);
                    Optional<BodySnapshot> fresh = bodies.read(player);
                    context.assertTrue(old.equals(fresh), "新旧读法同一刻读到的身体不同");
                    context.assertTrue(bodies.read(player).equals(byteRead(player)), "反过来读也应相同");
                    double[] byteMs = new double[BENCH_READS];
                    double[] inspectMs = new double[BENCH_READS];
                    for (int index = 0; index < BENCH_READS; index++) {
                        long start = System.nanoTime();
                        byteRead(player);
                        byteMs[index] = (System.nanoTime() - start) / 1e6;
                        start = System.nanoTime();
                        bodies.read(player);
                        inspectMs[index] = (System.nanoTime() - start) / 1e6;
                    }
                    LOGGER.info("HMREAD-BENCH crisis player inspect[ms] median={} p90={} bytes[ms] median={} p90={}",
                            percentile(inspectMs, 50), percentile(inspectMs, 90),
                            percentile(byteMs, 50), percentile(byteMs, 90));
                    testPlayer.close();
                })
                .thenSucceed();
    }

    @GameTest(maxTicks = 100)
    public void activityHostKeepsUnboundAndDeniedReplies(GameTestHelper context) {
        var host = new HumanoidActivityHost();
        // 不认领的身份：回未绑定，请求号照回。
        HealthHostResponse stranger = send(host, UUID.randomUUID().toString(), "test:nobody", 0);
        context.assertTrue(stranger.getUnbound(), "不认领的身份应回未绑定：" + stranger);
        // 认领了但身体号不对：回 ACCESS_DENIED，不写身体。
        var villager = context.spawn(EntityTypes.VILLAGER, 2, 2, 2);
        if (villager instanceof Mob mob) {
            mob.setNoAi(true /* aiDisabled */);
        }
        BodySnapshot body = new HumanoidHealthHost().inspect(villager.getStringUUID()).orElseThrow();
        HealthHostResponse denied = send(host, villager.getStringUUID(), "wrong:body", body.getRevision());
        context.assertTrue(denied.hasFailure() && denied.getFailure().getCode() == FailureCode.ACCESS_DENIED,
                "身体号不对应回 ACCESS_DENIED：" + denied);
        context.assertTrue(new HumanoidHealthHost().inspect(villager.getStringUUID()).orElseThrow().getRevision()
                == body.getRevision(), "被拒的活动不应改身体");
        context.succeed();
    }

    private static HealthHostResponse send(HumanoidActivityHost host, String subjectId, String bodyId, long revision) {
        String requestId = UUID.randomUUID().toString();
        var envelope = RequestEnvelope.newBuilder().setProtocolVersion(MeridianProtocol.VERSION).setRequestId(requestId)
                .setBodyCommand(BodyCommand.newBuilder().setBodyId(bodyId).setExpectedRevision(revision)
                        .setExecuteActivity(BodyActivity.getDefaultInstance()))
                .build();
        byte[] payload = ActivityHostProtobuf.encodeRequest(ActivityHostRequest.newBuilder()
                .setProtocolVersion(MeridianProtocol.VERSION).setRequestId(requestId).setSubjectId(subjectId)
                .setActivity(envelope).build());
        HealthHostResponse response = HealthHostProtobuf.decodeResponse(host.exchange("meridian_humanoid:test", payload));
        if (!response.getRequestId().equals(requestId)) {
            throw new AssertionError("请求号没照回");
        }
        return response;
    }

    /** 改之前招敌读身体的写法，原样留作对照。 */
    private static Optional<BodySnapshot> byteRead(ServerPlayer player) {
        String requestId = UUID.randomUUID().toString();
        byte[] payload = HealthHostProtobuf.encodeRequest(HealthHostRequest.newBuilder()
                .setProtocolVersion(MeridianProtocol.VERSION).setRequestId(requestId)
                .setSubjectId(player.getStringUUID()).setInspect(true /* inspect */).build());
        for (BodyHealthHost host : FabricLoader.getInstance().getEntrypoints("meridian_health_host",
                BodyHealthHost.class)) {
            HealthHostResponse response = HealthHostProtobuf.decodeResponse(host.exchange(payload));
            if (response.getRequestId().equals(requestId) && !response.hasFailure() && response.hasBody()) {
                return Optional.of(response.getBody());
            }
        }
        return Optional.empty();
    }

    private static String percentile(double[] values, int percent) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int index = Math.min(sorted.length - 1, (int) Math.ceil(percent / 100.0 * sorted.length) - 1);
        return String.format("%.3f", sorted[Math.max(0, index)]);
    }
}
