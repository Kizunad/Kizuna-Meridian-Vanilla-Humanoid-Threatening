package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.QiInventory;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages;
import net.minecraft.world.entity.LivingEntity;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 生人欠区域的账怎么还（待核 9，orch 12-06 定 A）。
 *
 * <ul>
 *   <li>每 5 秒给每个还欠着的已加载生人从它所在区域取走一笔（RegionDraw keep = true），想取的就是全部欠账，
 *       Human 按一秒的共享余量速率和库存截断；同 ID 重发直到 persisted，再按实际取到的减欠账。</li>
 *   <li>所在区域浓度低于 {@code region_debt_min_concentration} 就这一轮不取，欠账留着，不和在那里吐纳的玩家抢。
 *       速率上 Human 的余量本来就扣掉了吐纳的身体已占的部分。</li>
 *   <li>减了欠账的取走 ID 等世界完整存盘两次（实体 NBT 已带着减过的欠账落盘）再让 Human 遗忘，照骷髅的做法；
 *       一具身体待遗忘的超过 {@link #MAX_UNFORGOTTEN} 条就先不起新的取走（存盘关着时不会无限攒）。</li>
 *   <li>退场时交回「余额 − 没还的欠账」；不够就不交，剩下的作废，只记 debug 日志（刷怪笼旁会很多）。</li>
 * </ul>
 */
public final class HumanoidRegionDebts {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(HumanoidRegionDebts.class);
    static final int PERIOD_TICKS = 100;
    static final int MAX_UNFORGOTTEN = 180;
    private static final int SAVES_BEFORE_FORGET = 2;

    /** 还账走的区域口子；GameTest 按实体换成假区域，别的实体照旧走 Human。 */
    interface Ledger {
        double concentration(LivingEntity entity);

        HumanoidEnvironmentClient.Taken take(EnvironmentHostMessages.RegionDraw take);

        boolean forget(String id);
    }

    private static final Ledger HUMAN = new Ledger() {
        @Override
        public double concentration(LivingEntity entity) {
            var region = HumanoidFabric.region(entity).inventory();
            return region.regionPresent() ? region.concentration() : 0;
        }

        @Override
        public HumanoidEnvironmentClient.Taken take(EnvironmentHostMessages.RegionDraw take) {
            return HumanoidFabric.environment().take(take);
        }

        @Override
        public boolean forget(String id) {
            return HumanoidFabric.environment().forgetTake(id);
        }
    };

    private static final Set<LivingEntity> OWING = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final Map<UUID, Ledger> LEDGERS = new HashMap<>();
    /** 取走 ID → 登记时的完整存盘次数；减过欠账的才进来。实体退场后它的 ID 也留在这里等遗忘。 */
    private static final Map<String, Long> FORGET_AFTER = new LinkedHashMap<>();
    private static long saves;
    private static long ticks;

    private HumanoidRegionDebts() { }

    static void track(LivingEntity entity, HumanoidBodyState body) {
        // 身体绑到实体上时登记；不欠也没待遗忘的不登记。
        if (body == null || body.regionDebt().done()) {
            return;
        }
        OWING.add(entity);
        for (String id : body.regionDebt().unforgotten()) {
            FORGET_AFTER.putIfAbsent(id, saves);
        }
    }

    /**
     * 这只实体又从所在区域拿了 qi 这么多元（例如把别人放回区域的元收进自己身体），记成欠账，之后逐笔取走还上。
     * 没有身体的不记；没有区域的维度本来就没处还，也不记。
     * 区域一时查不到（Human 回失败，例如开服头几百刻）照记：元已经进了身体，不记就凭空多出来；还账时查不到会自己跳过。
     */
    public static void owe(LivingEntity entity, double qi) {
        HumanoidBodyState body = entity instanceof HumanoidEntityAccess access ? access.meridian$humanoidBody() : null;
        if (body == null || qi <= 0 || !regionPresentOrUnknown(entity)) {
            return;
        }
        body.regionDebt().owe(qi);
        track(entity, body);
    }

    private static boolean regionPresentOrUnknown(LivingEntity entity) {
        try {
            return HumanoidFabric.region(entity).inventory().regionPresent();
        } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
            return true;
        }
    }

    static void saved() {
        // 世界真写了盘（AFTER_SAVE，且不是 noSave 跳过的那种）才算一次。
        saves++;
    }

    static void clear() {
        // 停服：内存里的登记全清。没遗忘的 ID 还在实体 NBT 里，下次加载再登记；已退场实体的只能留给 Human。
        OWING.clear();
        FORGET_AFTER.clear();
        LEDGERS.clear();
        ticks = 0;
    }

    static void ledger(UUID entity, Ledger ledger) {
        // 只给 GameTest 用：这只实体的还账走假区域；传 null 恢复。
        if (ledger == null) {
            LEDGERS.remove(entity);
        } else {
            LEDGERS.put(entity, ledger);
        }
    }

    static void tick() {
        if (++ticks % PERIOD_TICKS != 0) {
            return;
        }
        forgetDue();
        var iterator = OWING.iterator();
        while (iterator.hasNext()) {
            LivingEntity entity = iterator.next();
            if (entity.isRemoved()) {
                iterator.remove();
                continue;
            }
            HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
            if (body == null) {
                iterator.remove();
                continue;
            }
            try {
                step(entity, body);
            } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
                LOGGER.debug("生人还账暂不可用 subject={}: {}", entity.getStringUUID(), unavailable.getMessage());
            } catch (RuntimeException failure) {
                // 别的错是宿主故障：这只先不还了（欠账留在 NBT 里，下次加载再登记），不让服务器 tick 跟着崩。
                LOGGER.error("生人还账失败，先停掉这只 subject={}", entity.getStringUUID(), failure);
                iterator.remove();
                continue;
            }
            if (body.regionDebt().done()) {
                iterator.remove();
            }
        }
    }

    /** 还一轮：先把在途的那笔问到 persisted，没有在途的再按区域浓度决定起不起新的一笔。 */
    static void step(LivingEntity entity, HumanoidBodyState body) {
        HumanoidRegionDebt debt = body.regionDebt();
        Ledger ledger = LEDGERS.getOrDefault(entity.getUUID(), HUMAN);
        forgetOwn(debt, ledger);
        if (debt.inFlight().isEmpty()) {
            if (debt.owed() == 0 || debt.unforgotten().size() >= MAX_UNFORGOTTEN
                    || ledger.concentration(entity) < HumanoidFabric.config().regionDebtMinConcentration()) {
                return;
            }
            debt.start(HumanoidRegionDebt.Take.fresh(entity.level().dimension().identifier().toString(),
                    entity.getBlockX(), entity.getBlockZ(), debt.owed()));
        }
        var take = debt.inFlight().orElseThrow();
        var taken = ledger.take(request(take));
        if (taken.persisted()) {
            debt.paid(taken.qi());
            FORGET_AFTER.put(take.id(), saves);
        } else {
            debt.taken(taken.qi());
        }
    }

    /**
     * 实体永久退场：在途那笔再问一次，问到了就按取到的减（不管 persisted，人已经没了，不能再等），
     * 然后按比例扣掉没还的欠账，返回真正要交回区域的部分。
     */
    static QiInventory removed(LivingEntity entity, HumanoidBodyState body, QiInventory released) {
        HumanoidRegionDebt debt = body.regionDebt();
        OWING.remove(entity);
        Ledger ledger = LEDGERS.getOrDefault(entity.getUUID(), HUMAN);
        var inFlight = debt.inFlight();
        if (inFlight.isPresent()) {
            try {
                debt.paid(ledger.take(request(inFlight.get())).qi());
            } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
                // 问不到：按没取到算，这笔 ID 不再重发；Human 那边要是其实取了，区域少这一笔（只在宿主故障时）。
                debt.paid(0);
            }
        }
        for (String id : debt.unforgotten()) {
            FORGET_AFTER.putIfAbsent(id, saves);
        }
        var net = debt.net(released);
        if (net.voided() > 0) {
            LOGGER.debug("生人退场时欠账没还清，作废 subject={} voided={}", entity.getStringUUID(), net.voided());
        }
        return net.released();
    }

    private static void forgetOwn(HumanoidRegionDebt debt, Ledger ledger) {
        // 存够两次盘的 ID 让 Human 遗忘，确认写盘后从身体里删掉。
        for (String id : debt.unforgotten()) {
            Long since = FORGET_AFTER.get(id);
            if (since == null) {
                FORGET_AFTER.put(id, saves);
            } else if (saves - since >= SAVES_BEFORE_FORGET && ledger.forget(id)) {
                FORGET_AFTER.remove(id);
                debt.forgotten(id);
            }
        }
    }

    private static void forgetDue() {
        // 已退场实体留下的 ID：没有身体可删，到期直接让 Human 遗忘。还在身体里的由 forgetOwn 管。
        var owned = new java.util.HashSet<String>();
        for (LivingEntity entity : OWING) {
            HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
            if (body != null) {
                owned.addAll(body.regionDebt().unforgotten());
            }
        }
        var iterator = FORGET_AFTER.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (owned.contains(entry.getKey()) || saves - entry.getValue() < SAVES_BEFORE_FORGET) {
                continue;
            }
            try {
                if (HUMAN.forget(entry.getKey())) {
                    iterator.remove();
                }
            } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
                return;
            }
        }
    }

    private static EnvironmentHostMessages.RegionDraw request(HumanoidRegionDebt.Take take) {
        return EnvironmentHostMessages.RegionDraw.newBuilder()
                .setDrawId(take.id())
                .setPosition(EnvironmentHostMessages.RegionQuery.newBuilder()
                        .setDimensionId(take.dimension())
                        .setBlockX(take.blockX())
                        .setBlockZ(take.blockZ()))
                .setAmount(take.amount())
                .setKeep(true)
                .build();
    }
}
