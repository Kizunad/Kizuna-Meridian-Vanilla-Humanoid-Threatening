package dev.kizuna.meridian.humanoid.fabric;

import static dev.kizuna.meridian.humanoid.fabric.HumanoidGameTestTicks.DEFAULT_TIMEOUT;

import dev.kizuna.meridian.core.QiAccounting;
import dev.kizuna.meridian.core.QiInventory;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.RegionDraw;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.ActivityMessages.BodyActivity;
import dev.kizuna.meridian.protocol.pb.ActivityMessages.QiAccountChange;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueHostRequest;
import dev.kizuna.meridian.technique.server.TechniqueProtocol;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * 待核 9：生人出生欠所在区域的元，逐笔取走还上，死时只交回没欠的部分。
 * 守恒口径是「区域 + 身体 − 欠账」不变。还账走按实体换上的假区域，别的测试的生人碰不到它，库存才数得清。
 */
public final class HumanoidRegionDebtGameTest {
    private static final double STOCK = 1_000_000;
    private static final double RELATIVE = 1e-9;

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void birthDebtIsRepaidAndRegionPlusBodyIsConserved(GameTestHelper context) {
        // 出生：欠账等于身体总元，区域还没动。逐笔还：每一笔都是区域少多少、欠账就少多少，直到还清。
        var region = new FakeRegion(STOCK, 1.0);
        var entity = owingVillager(context, region);
        try {
            var body = body(entity);
            double total = body.releaseInventory().totalQi();
            var debt = body.regionDebt();
            context.assertTrue(total > 0, "出生的生人身体里没有元，测不出欠账");
            context.assertTrue(near(debt.owed(), total, total), "出生欠账不等于身体总元：欠 " + debt.owed() + "，身体 " + total);
            region.rate = total / 3.5;
            double conserved = region.stock + total - debt.owed();
            for (int round = 0; round < 20 && debt.owed() > 0; round++) {
                HumanoidRegionDebts.step(entity, body);
                // 在途那笔区域已经扣了、欠账要等 persisted 才减，所以守恒要把它算进去。
                double inFlight = debt.inFlight().map(take -> region.takes.getOrDefault(take.id(), 0.0)).orElse(0.0);
                double now = region.stock + body.releaseInventory().totalQi() - debt.owed() + inFlight;
                context.assertTrue(near(now, conserved, STOCK), "还账第 " + round + " 轮「区域 + 身体 − 欠账」变了："
                        + conserved + " → " + now);
            }
            context.assertTrue(debt.owed() == 0 && debt.inFlight().isEmpty(), "20 轮还没还清：还欠 " + debt.owed());
            context.assertTrue(near(region.stock, STOCK - total, STOCK), "还清后区域少的不等于身体总元：区域 " + region.stock);
            context.assertTrue(region.takes.size() >= 4, "区域一次给得起的少于欠账，却没有分几笔还：" + region.takes.size());
            // persisted 之前不减欠账：每笔都先回一次没写盘，第二次才确认，所以请求数是笔数的两倍。
            context.assertTrue(region.requests == 2 * region.takes.size(), "没等 persisted 就减了欠账");
            // 减过欠账的取走 ID 等两次完整存盘再遗忘，遗忘写盘后从身体里删掉。
            context.assertTrue(region.forgotten.isEmpty(), "还没存盘就让 Human 遗忘了取走");
            HumanoidRegionDebts.saved();
            HumanoidRegionDebts.saved();
            HumanoidRegionDebts.step(entity, body);
            context.assertTrue(region.forgotten.equals(region.takes.keySet()), "存够两次盘没有遗忘全部取走");
            context.assertTrue(debt.done(), "遗忘写盘后身体里还留着取走 ID");
        } finally {
            HumanoidRegionDebts.ledger(entity.getUUID(), null);
            entity.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void thinRegionPausesRepaymentAndKeepsTheDebt(GameTestHelper context) {
        // 区域浓度低于 region_debt_min_concentration 就不取，不和吐纳的玩家抢；浓度回来再接着还。
        double line = HumanoidFabric.config().regionDebtMinConcentration();
        var region = new FakeRegion(STOCK, line / 2);
        var entity = owingVillager(context, region);
        try {
            var body = body(entity);
            double owed = body.regionDebt().owed();
            context.assertTrue(owed > 0, "出生没有欠账");
            HumanoidRegionDebts.step(entity, body);
            HumanoidRegionDebts.step(entity, body);
            context.assertTrue(region.requests == 0 && body.regionDebt().owed() == owed && region.stock == STOCK,
                    "区域浓度低于还账线仍在取走");
            region.concentration = line;
            region.rate = owed / 4;
            HumanoidRegionDebts.step(entity, body);
            HumanoidRegionDebts.step(entity, body);
            context.assertTrue(near(body.regionDebt().owed(), owed * 3 / 4, owed),
                    "浓度回到还账线没有接着还：还欠 " + body.regionDebt().owed());
        } finally {
            HumanoidRegionDebts.ledger(entity.getUUID(), null);
            entity.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void deathReturnsOnlyWhatIsNotOwed(GameTestHelper context) throws Exception {
        // 还了一半死：交回「余额 − 欠账」，区域 + 交回的 = 出生前区域。一点没还就死：什么都不交，欠账作废。
        var region = new FakeRegion(STOCK, 1.0);
        var half = owingVillager(context, region);
        var none = owingVillager(context, new FakeRegion(STOCK, 0));
        try {
            var body = body(half);
            double total = body.releaseInventory().totalQi();
            region.rate = total / 4;
            for (int round = 0; round < 4; round++) {
                HumanoidRegionDebts.step(half, body);
            }
            double owed = body.regionDebt().owed();
            context.assertTrue(near(owed, total / 2, total) && body.regionDebt().inFlight().isEmpty(),
                    "夹具要求还了一半、没有在途：还欠 " + owed);
            half.remove(Entity.RemovalReason.KILLED);
            double released = released(half);
            context.assertTrue(near(released, total - owed, total), "死时交回的不是余额减欠账：交回 " + released
                    + "，余额 " + total + "，欠 " + owed);
            context.assertTrue(near(region.stock + released, STOCK, STOCK), "区域 + 交回的不等于出生前的区域");

            context.assertTrue(body(none).regionDebt().owed() > 0, "一点没还的夹具没有欠账");
            none.remove(Entity.RemovalReason.KILLED);
            double leaked = released(none);
            context.assertTrue(leaked <= RELATIVE * STOCK, "一点没还就死了还交回了元：" + leaked);
        } finally {
            HumanoidRegionDebts.ledger(half.getUUID(), null);
            HumanoidRegionDebts.ledger(none.getUUID(), null);
            half.discard();
            none.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void activityReleaseIsHandedOverOnceAfterPayingTheDebt(GameTestHelper context) throws Exception {
        // 活动放出的元：同一请求重发不再交一次；还欠着区域的先抵欠账，不欠了才进释放账本。
        var region = new FakeRegion(STOCK, 1.0);
        var entity = owingVillager(context, region);
        try {
            var body = body(entity);
            double total = body.releaseInventory().totalQi();
            var debt = body.regionDebt();
            double born = debt.owed();
            double first = spend(context, entity, 0.5);
            HumanoidActivityReleases.flush(entity, body);
            context.assertTrue(near(debt.owed(), born - first, total), "放出的元没有先抵欠账：原欠 " + born
                    + "，放出 " + first + "，还欠 " + debt.owed());
            context.assertTrue(released(entity) <= RELATIVE * total, "还欠着就把元交回了区域：" + released(entity));

            region.rate = total;
            HumanoidRegionDebts.step(entity, body);
            HumanoidRegionDebts.step(entity, body);
            context.assertTrue(debt.owed() == 0, "夹具要求欠账已还清：" + debt.owed());
            double second = spend(context, entity, 0.5);
            HumanoidActivityReleases.flush(entity, body);
            HumanoidActivityReleases.flush(entity, body);
            context.assertTrue(near(released(entity), second, total), "交回区域的不等于放出的一次：放出 " + second
                    + "，交回 " + released(entity));
            // 整笔账：区域少的 = 还在身体里的 + 没有别处可去的 0。
            double kept = body.releaseInventory().totalQi();
            context.assertTrue(near(region.stock + released(entity) + kept, STOCK, STOCK), "区域 + 交回的 + 身体变了");
        } finally {
            HumanoidRegionDebts.ledger(entity.getUUID(), null);
            entity.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void activityReleaseIsHandedOverBeforeTheBodyIsSaved(GameTestHelper context) throws Exception {
        // 攒着的元不进实体 NBT，所以存盘前必须先交掉，读回来才不会少。
        var entity = owingVillager(context, new FakeRegion(STOCK, 1.0));
        try {
            var body = body(entity);
            body.regionDebt(HumanoidRegionDebt.none());
            double spent = spend(context, entity, 0.5);
            context.assertTrue(released(entity) == 0, "还没到交回的时候就进了账本");
            HumanoidFabric.beforeEntitySave(entity);
            context.assertTrue(near(released(entity), spent, spent), "存盘前没交回攒着的元：" + released(entity));
        } finally {
            HumanoidRegionDebts.ledger(entity.getUUID(), null);
            entity.discard();
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void spawnedAndKilledAtOnceLeavesTheRegionUnchanged(GameTestHelper context) throws Exception {
        // 刷出来就出招、立刻打死：区域 + 交回的 = 出生前，不多不少。三种：攒着的元没交就死、交过再死、
        // 还账的一笔取走在途（Human 回了取到多少但没 persisted）时出招再死。
        for (int variant = 0; variant < 3; variant++) {
            var region = new FakeRegion(STOCK, 1.0);
            var entity = owingVillager(context, region);
            try {
                var body = body(entity);
                double total = body.releaseInventory().totalQi();
                if (variant == 2) {
                    region.rate = total / 4;
                    HumanoidRegionDebts.step(entity, body);
                    context.assertTrue(body.regionDebt().inFlight().isPresent() && region.stock < STOCK,
                            "夹具要求有一笔取走在途、区域已经扣了");
                }
                double spent = spend(context, entity, 0.5);
                context.assertTrue(spent > 0, "出招没有放出元");
                if (variant > 0) {
                    HumanoidActivityReleases.flush(entity, body);
                }
                entity.remove(Entity.RemovalReason.KILLED);
                double back = released(entity);
                context.assertTrue(near(region.stock + back, STOCK, STOCK), "第 " + variant + " 种：区域 + 交回的不等于出生前："
                        + "区域 " + region.stock + "，交回 " + back + "，出招放出 " + spent + "，身体 " + total);
            } finally {
                HumanoidRegionDebts.ledger(entity.getUUID(), null);
                entity.discard();
            }
        }
        context.succeed();
    }

    private static double spend(GameTestHelper context, LivingEntity entity, double share) {
        // 经正式功法宿主提交一笔只放元的活动，同一个请求连发两次；返回放出的量。
        var session = HumanoidTechniqueHost.prepare(entity);
        var snapshot = session.body().snapshot();
        var change = QiAccountChange.newBuilder();
        BodyMessages.QiInventory stored = null;
        for (var organ : snapshot.getOrganStatesList()) {
            if (stored == null && organ.getBuffer().getEntriesCount() > 0) {
                stored = organ.getBuffer();
                change.setOrganId(organ.getId());
            }
        }
        for (var meridian : snapshot.getMeridianStatesList()) {
            if (stored == null && meridian.getLumenQi().getEntriesCount() > 0) {
                stored = meridian.getLumenQi();
                change.setLumenId(meridian.getId());
            }
        }
        context.assertTrue(stored != null, "身体里没有能放的元");
        QiInventory before = BodyProtobuf.fromInventory(stored);
        QiInventory released = before.takeProportionally(before.totalQi() * share, Double.MAX_VALUE);
        var request = TechniqueHostRequest.newBuilder()
                .setEntityUuid(entity.getStringUUID())
                .setRequestId(UUID.randomUUID().toString())
                .setExpectedRevision(session.body().currentBody().revision())
                .setActivity(BodyActivity.newBuilder()
                        .addAccounts(change.setExpected(stored)
                                .setReplacement(BodyProtobuf.toInventory(QiAccounting.debit(before, released))))
                        .setReleasedQi(BodyProtobuf.toInventory(released)))
                .build();
        for (int sent = 0; sent < 2; sent++) {
            var response = TechniqueProtocol.decodeHostResponse(new HumanoidTechniqueHost()
                    .exchange(TechniqueProtocol.encodeHost(request)));
            context.assertTrue(response.hasActivity(), "第 " + (sent + 1) + " 次提交没有成功：" + response);
        }
        return released.totalQi();
    }

    private static LivingEntity owingVillager(GameTestHelper context, FakeRegion region) {
        // 先给这个 UUID 换上假区域，再让身体出生，还账从第一笔起就只走假区域。
        UUID id = UUID.randomUUID();
        HumanoidRegionDebts.ledger(id, region);
        var entity = AuditReproSupport.villager(context, id);
        entity.setNoAi(true /* noAi */);
        var response = AuditReproSupport.inspect(entity);
        context.assertTrue(response.hasBody(), "生人身体没有出生：" + response);
        return entity;
    }

    private static HumanoidBodyState body(LivingEntity entity) {
        return ((HumanoidEntityAccess) entity).meridian$humanoidBody();
    }

    private static double released(LivingEntity entity) throws Exception {
        // 读生产账本里这只实体排着的释放。
        return AuditReproSupport.pending(HumanoidFabric.worldState()).stream()
                .filter(entry -> entry.getReleaseId().startsWith("meridian_humanoid:" + entity.getUUID() + ":"))
                .mapToDouble(entry -> BodyProtobuf.fromInventory(entry.getReleasedQi()).totalQi()).sum();
    }

    private static boolean near(double actual, double expected, double scale) {
        return Math.abs(actual - expected) <= RELATIVE * Math.max(1, Math.abs(scale));
    }

    /** 只给一只实体用的区域：一次最多给 rate，首次回 persisted=false、同 ID 再问才确认，同 ID 不重复扣。 */
    private static final class FakeRegion implements HumanoidRegionDebts.Ledger {
        double stock;
        double concentration;
        double rate = Double.MAX_VALUE;
        int requests;
        final Map<String, Double> takes = new HashMap<>();
        final Set<String> forgotten = new HashSet<>();

        FakeRegion(double stock, double concentration) {
            this.stock = stock;
            this.concentration = concentration;
        }

        @Override
        public double concentration(LivingEntity entity) {
            return concentration;
        }

        @Override
        public HumanoidEnvironmentClient.Taken take(RegionDraw take) {
            requests++;
            if (!take.getKeep()) {
                throw new IllegalStateException("还账发的不是取走");
            }
            Double first = takes.get(take.getDrawId());
            if (first != null) {
                return new HumanoidEnvironmentClient.Taken(first, true);
            }
            double qi = Math.min(take.getAmount(), Math.min(rate, stock));
            stock -= qi;
            takes.put(take.getDrawId(), qi);
            return new HumanoidEnvironmentClient.Taken(qi, false);
        }

        @Override
        public boolean forget(String id) {
            forgotten.add(id);
            return true;
        }
    }
}
