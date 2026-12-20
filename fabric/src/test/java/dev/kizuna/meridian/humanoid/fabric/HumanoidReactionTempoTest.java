package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.human.server.HumanBirth;
import dev.kizuna.meridian.human.server.HumanContent;
import dev.kizuna.meridian.protocol.AddonProtobuf;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** 挨打反应播放倍率的公式边界。 */
public final class HumanoidReactionTempoTest {
    private static final double EPSILON = 1.0E-6;

    @Test
    public void soundAdultPlaysAtFullSpeed() {
        assertEquals(1, HumanoidReactionTempo.rate(1, 0, 1), EPSILON);
    }

    @Test
    public void strongerThanReferenceNeverSpeedsUp() {
        // 剪辑只往慢里播：爆发比再高也封顶原速。
        assertEquals(1, HumanoidReactionTempo.rate(2.5, 0, 1), EPSILON);
    }

    @Test
    public void factorsMultiply() {
        // 0.9 × (1 − 0.5 × 0.2) × 0.95 = 0.7695
        assertEquals(0.9 * 0.9 * 0.95, HumanoidReactionTempo.rate(0.9, 0.2, 0.95), EPSILON);
    }

    @Test
    public void fullyTiredHalvesButNoLower() {
        assertEquals(0.625, HumanoidReactionTempo.rate(1.25, 1, 1), EPSILON);
        assertEquals(HumanoidReactionTempo.SLOWEST, HumanoidReactionTempo.rate(1, 1, 1), EPSILON);
    }

    @Test
    public void floorHoldsForBrokenLegsAndFrailBodies() {
        assertEquals(HumanoidReactionTempo.SLOWEST, HumanoidReactionTempo.rate(1, 0, 0), EPSILON);
        assertEquals(HumanoidReactionTempo.SLOWEST, HumanoidReactionTempo.rate(0.1, 0, 1), EPSILON);
        assertEquals(HumanoidReactionTempo.SLOWEST, HumanoidReactionTempo.rate(-3, 0, 1), EPSILON);
    }

    @Test
    public void outOfRangeInputsAreClamped() {
        // 疲劳比超过 1、伤势比超过 1 都按边界算，不会把倍率推出 (0,1]。
        assertEquals(HumanoidReactionTempo.SLOWEST, HumanoidReactionTempo.rate(1, 7, 1), EPSILON);
        assertEquals(0.8, HumanoidReactionTempo.rate(0.8, -1, 3), EPSILON);
    }

    @Test
    public void nonFiniteInputsFallBackToSound() {
        assertEquals(1, HumanoidReactionTempo.rate(Double.NaN, Double.NaN, Double.NaN), EPSILON);
        assertEquals(1, HumanoidReactionTempo.rate(Double.POSITIVE_INFINITY, 0, 1), EPSILON);
    }

    @Test
    public void rateAlwaysInsidePlayableRange() {
        for (double burst = -1; burst <= 3; burst += 0.25) {
            for (double fatigue = -0.5; fatigue <= 1.5; fatigue += 0.25) {
                for (double injury = -0.5; injury <= 1.5; injury += 0.25) {
                    float rate = HumanoidReactionTempo.rate(burst, fatigue, injury);
                    assertTrue(rate >= HumanoidReactionTempo.SLOWEST && rate <= 1);
                }
            }
        }
    }

    @Test
    public void freshTemplateBodyIsTheReference() {
        // 正式人体模板新生的身体：腿部爆发比为一，不累不伤，按原速播。
        assertEquals(1, HumanoidReactionTempo.rate(fresh()), EPSILON);
        assertTrue(HumanoidReactionTempo.referenceLegWatts() > 0);
    }

    private static BodySnapshot fresh() {
        var template = AddonProtobuf.decodeBundle(HumanContent.payload()).getTemplates(0);
        var time = BodyMessages.TimeCursor.newBuilder().setDomain("test:world").setEpoch("react-tempo")
                .setElapsedMillis(0).build();
        return BodyProtobuf.decodeSnapshot(HumanBirth.candidate(template, "test-humanoid", time));
    }
}
