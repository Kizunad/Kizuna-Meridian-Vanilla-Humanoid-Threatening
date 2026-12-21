package dev.kizuna.meridian.humanoid.fabric;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.kizuna.meridian.core.Qi;
import dev.kizuna.meridian.core.QiInventory;
import java.util.List;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import org.junit.Test;

/** 待核 9 生人欠账：还一笔怎么减、存档往返、坏字段拒绝、退场怎么扣。 */
public class HumanoidRegionDebtTest {
    private static final QiInventory BODY = new QiInventory(List.of(
            new Qi(Qi.QiAttribute.FIRE, 30, 0.1), new Qi(Qi.QiAttribute.WATER, 70, 0.5)));

    @Test
    public void paidTakesReduceTheDebtOnlyByWhatWasTaken() {
        // 一笔取走确认后按实际取到的减，ID 转进待遗忘；遗忘完、还清了才算了结。
        var debt = HumanoidRegionDebt.owing(100);
        var take = HumanoidRegionDebt.Take.fresh("minecraft:overworld", 1, 2, 100);
        debt.start(take);
        assertThrows(IllegalStateException.class, () -> debt.start(take));
        debt.paid(40);
        assertEquals(60, debt.owed(), 0);
        assertTrue(debt.inFlight().isEmpty());
        assertEquals(List.of(take.id()), debt.unforgotten());
        debt.start(HumanoidRegionDebt.Take.fresh("minecraft:overworld", 1, 2, 60));
        debt.paid(1000);
        assertEquals(0, debt.owed(), 0);
        assertFalse(debt.done());
        debt.unforgotten().forEach(debt::forgotten);
        assertTrue(debt.done());
    }

    @Test
    public void debtSurvivesTheEntitySaveWithItsTakeInFlight() {
        // 在途那笔和待遗忘的 ID 跟着存档走，读回来用同一个 ID 重发。
        var debt = HumanoidRegionDebt.owing(100);
        debt.start(HumanoidRegionDebt.Take.fresh("minecraft:overworld", -5, 9, 100));
        debt.paid(25);
        var take = HumanoidRegionDebt.Take.fresh("minecraft:the_nether", 3, -4, 75);
        debt.start(take);
        var loaded = HumanoidRegionDebt.load(debt.save());
        assertEquals(75, loaded.owed(), 0);
        assertEquals(take, loaded.inFlight().orElseThrow());
        assertEquals(debt.unforgotten(), loaded.unforgotten());
    }

    @Test
    public void releasesPayTheDebtButLeaveRoomForWhatIsInFlight() {
        // 放出的元先抵欠账；在途那笔没回过按请求的整笔留额度，回过只留实际取到的；owe 加欠账。
        var debt = HumanoidRegionDebt.owing(100);
        assertEquals(0, debt.offset(new QiInventory(List.of(new Qi(Qi.QiAttribute.FIRE, 30, 0.1)))).totalQi(), 1e-9);
        assertEquals(70, debt.owed(), 1e-9);
        debt.start(HumanoidRegionDebt.Take.fresh("minecraft:overworld", 1, 2, 70));
        assertEquals(10, debt.offset(BODY.takeProportionally(10, Double.MAX_VALUE)).totalQi(), 1e-9);
        assertEquals(70, debt.owed(), 1e-9);
        debt.taken(20);
        var loaded = HumanoidRegionDebt.load(debt.save());
        assertEquals(5, loaded.offset(BODY.takeProportionally(55, Double.MAX_VALUE)).totalQi(), 1e-9);
        assertEquals(20, loaded.owed(), 1e-9);
        loaded.paid(20);
        assertEquals(0, loaded.owed(), 0);
        loaded.owe(12.5);
        assertEquals(12.5, loaded.owed(), 0);
        assertThrows(IllegalArgumentException.class, () -> loaded.owe(-1));
    }

    @Test
    public void malformedDebtIsRejectedNotTreatedAsNothingOwed() {
        var good = HumanoidRegionDebt.owing(10).save();
        var missing = good.copy();
        missing.remove("owed");
        assertThrows(IllegalArgumentException.class, () -> HumanoidRegionDebt.load(missing));
        var wrongType = good.copy();
        wrongType.putInt("owed", 10);
        assertThrows(IllegalArgumentException.class, () -> HumanoidRegionDebt.load(wrongType));
        var negative = good.copy();
        negative.putDouble("owed", -1);
        assertThrows(IllegalArgumentException.class, () -> HumanoidRegionDebt.load(negative));
        var badIds = good.copy();
        var ids = new ListTag();
        ids.add(IntTag.valueOf(1));
        badIds.put("unforgotten", ids);
        assertThrows(IllegalArgumentException.class, () -> HumanoidRegionDebt.load(badIds));
        var badTake = good.copy();
        var take = new CompoundTag();
        take.putString("id", "x");
        badTake.put("in_flight", take);
        assertThrows(IllegalArgumentException.class, () -> HumanoidRegionDebt.load(badTake));
    }

    @Test
    public void removalReturnsTheBodyMinusWhatIsStillOwed() {
        // 不欠：原样交回。欠一部分：按比例扣掉欠账。欠得比身体还多：不交，剩下的作废。
        var clear = HumanoidRegionDebt.none().net(BODY);
        assertEquals(BODY, clear.released());
        assertEquals(0, clear.voided(), 0);

        var partial = HumanoidRegionDebt.owing(40).net(BODY);
        assertEquals(60, partial.released().totalQi(), 1e-9);
        assertEquals(0, partial.voided(), 0);
        double fireShare = partial.released().entries().stream()
                .filter(qi -> qi.attribute().equals(Qi.QiAttribute.FIRE)).mapToDouble(Qi::amount).sum();
        assertEquals(18, fireShare, 1e-9);

        var deep = HumanoidRegionDebt.owing(130).net(BODY);
        assertTrue(deep.released().entries().isEmpty());
        assertEquals(30, deep.voided(), 1e-9);
    }
}
