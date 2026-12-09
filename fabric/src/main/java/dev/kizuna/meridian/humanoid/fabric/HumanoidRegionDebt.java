package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.QiInventory;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 一具生人身体欠区域的元（待核 9）。出生时身体里的元全记成欠账，之后从所在区域逐笔取走（RegionTake）还上；
 * 死亡、丢弃时交回「身体余额 − 没还的欠账」。守恒口径：区域 + 身体 − 欠账 不变。
 *
 * <p>欠账、在途的那笔取走、还没让 Human 遗忘的取走 ID 和身体一起存在实体 NBT 里，崩服时同存同丢。
 * 欠账不是取来的元：身体出生就有这些元，Human「持有方 persisted 前不记账」管的是取走的元，这里取走只减欠账，
 * 也照它的规矩，persisted 之后才减。
 */
final class HumanoidRegionDebt {
    /** 低于这个数的欠账按已还清算（和 Framework 的最小可流转量同一量级，取不出来的零头不再追）。 */
    static final double SETTLED_BELOW = 1e-6;
    private static final String ID_PREFIX = "meridian_humanoid:debt/";

    /** 在途的一笔取走：ID、维度、方块坐标、想取的元数。重发时原样再发，Human 按 ID 去重。 */
    record Take(String id, String dimension, int blockX, int blockZ, double amount) {
        Take {
            if (id == null || id.isBlank() || dimension == null || dimension.isBlank()
                    || !Double.isFinite(amount) || amount <= 0) {
                throw new IllegalArgumentException("生人欠账的取走请求无效");
            }
        }

        static Take fresh(String dimension, int blockX, int blockZ, double amount) {
            return new Take(ID_PREFIX + UUID.randomUUID(), dimension, blockX, blockZ, amount);
        }
    }

    private double owed;
    private Take inFlight;
    private final LinkedHashSet<String> unforgotten = new LinkedHashSet<>();

    private HumanoidRegionDebt(double owed) {
        this.owed = owed;
    }

    static HumanoidRegionDebt none() {
        // 存量生人、没有区域的维度出生的、测试直接恢复的身体都不欠。
        return new HumanoidRegionDebt(0);
    }

    static HumanoidRegionDebt owing(double qi) {
        if (!Double.isFinite(qi) || qi < 0) {
            throw new IllegalArgumentException("生人欠账必须是非负有限值：" + qi);
        }
        return new HumanoidRegionDebt(qi < SETTLED_BELOW ? 0 : qi);
    }

    double owed() {
        return owed;
    }

    Optional<Take> inFlight() {
        return Optional.ofNullable(inFlight);
    }

    List<String> unforgotten() {
        return List.copyOf(unforgotten);
    }

    /** 欠账还清、没有在途、也没有待遗忘的 ID：这具身体以后不用再管。 */
    boolean done() {
        return owed == 0 && inFlight == null && unforgotten.isEmpty();
    }

    void start(Take take) {
        if (inFlight != null) {
            throw new IllegalStateException("上一笔取走还没确认");
        }
        inFlight = take;
    }

    /** 在途那笔 Human 已确认：取到多少减多少，ID 转进待遗忘。 */
    void paid(double qi) {
        if (inFlight == null) {
            throw new IllegalStateException("没有在途的取走");
        }
        owed = Math.max(0, owed - Math.max(0, qi));
        if (owed < SETTLED_BELOW) {
            owed = 0;
        }
        unforgotten.add(inFlight.id());
        inFlight = null;
    }

    void forgotten(String id) {
        unforgotten.remove(id);
    }

    /**
     * 身体退场时要交回的部分：按比例扣掉没还的欠账；不够扣就什么都不交，剩下的欠账作废。
     * 返回值里 voided 是作废的欠账（调用方只记 debug 日志）。
     */
    Net net(QiInventory released) {
        double total = released.totalQi();
        if (owed == 0) {
            return new Net(released, 0);
        }
        if (total - owed < SETTLED_BELOW) {
            return new Net(QiInventory.empty(), Math.max(0, owed - total));
        }
        return new Net(released.takeProportionally(total - owed, Double.MAX_VALUE), 0);
    }

    record Net(QiInventory released, double voided) { }

    CompoundTag save() {
        var tag = new CompoundTag();
        tag.putDouble("owed", owed);
        if (inFlight != null) {
            var take = new CompoundTag();
            take.putString("id", inFlight.id());
            take.putString("dimension", inFlight.dimension());
            take.putInt("block_x", inFlight.blockX());
            take.putInt("block_z", inFlight.blockZ());
            take.putDouble("amount", inFlight.amount());
            tag.put("in_flight", take);
        }
        var ids = new ListTag();
        for (String id : unforgotten) {
            ids.add(StringTag.valueOf(id));
        }
        tag.put("unforgotten", ids);
        return tag;
    }

    static HumanoidRegionDebt load(CompoundTag tag) {
        // 坏的欠账字段和坏的身体一样拒绝，交给实体读档的失败隔离；不当作「不欠」静默放过。
        if (!has(tag, "owed", Tag.TAG_DOUBLE) || !has(tag, "unforgotten", Tag.TAG_LIST)) {
            throw new IllegalArgumentException("生人欠账字段缺失");
        }
        var debt = owing(tag.getDouble("owed").orElseThrow());
        if (tag.contains("in_flight")) {
            var take = tag.getCompound("in_flight").orElseThrow(
                    () -> new IllegalArgumentException("生人欠账的在途取走字段类型无效"));
            if (!has(take, "id", Tag.TAG_STRING) || !has(take, "dimension", Tag.TAG_STRING)
                    || !has(take, "block_x", Tag.TAG_INT) || !has(take, "block_z", Tag.TAG_INT)
                    || !has(take, "amount", Tag.TAG_DOUBLE)) {
                throw new IllegalArgumentException("生人欠账的在途取走字段缺失");
            }
            debt.inFlight = new Take(take.getString("id").orElseThrow(), take.getString("dimension").orElseThrow(),
                    take.getInt("block_x").orElseThrow(), take.getInt("block_z").orElseThrow(),
                    take.getDouble("amount").orElseThrow());
        }
        ListTag ids = (ListTag) tag.get("unforgotten");
        for (int index = 0; index < ids.size(); index++) {
            if (ids.get(index).getId() != Tag.TAG_STRING) {
                throw new IllegalArgumentException("生人欠账的待遗忘列表类型无效");
            }
            String id = ids.getString(index).orElseThrow();
            if (id.isBlank() || !debt.unforgotten.add(id)) {
                throw new IllegalArgumentException("生人欠账的待遗忘 ID 无效");
            }
        }
        return debt;
    }

    private static boolean has(CompoundTag tag, String key, byte type) {
        // 26.2 按名取值会跨数值类型转换，先核对原始标签类型。
        Tag value = tag.get(key);
        return value != null && value.getId() == type;
    }
}
