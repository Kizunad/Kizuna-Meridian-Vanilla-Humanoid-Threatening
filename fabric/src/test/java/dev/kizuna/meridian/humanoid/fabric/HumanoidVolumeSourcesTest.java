package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidBrainConfigLoader;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.humanoid.server.VolumeTable;
import dev.kizuna.meridian.protocol.pb.BodyMessages.Realm;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.VolumeSource;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class HumanoidVolumeSourcesTest {
    private static final int DEFAULT_SOURCES = 60;
    private static final int DEFAULT_PAIRS = 34;
    private static final double RARE = 0.1;
    private static final double HALF = 0.5;
    private static final double TOLERANCE = 1e-9;
    private static final String FIRST = "example:first";
    private static final String MIDDLE = "example:middle";
    private static final String LAST = "example:last";

    @Test
    public void defaultTableRegistersEveryGrantedVolumeOnce() {
        // 缺省学卷表的游炁、真炁两档逐条登记：共 60 条授卷，去掉两档重复是 34 对「物种×卷」。
        var sources = HumanoidVolumeSources.sources(
                HumanoidBrainConfigLoader.defaults().volumes(), volume -> List.of());
        assertEquals(DEFAULT_SOURCES, sources.size());
        long pairs = sources.stream().map(source -> source.getKnower().getEntityType() + " " + source.getVolumeId())
                .distinct().count();
        assertEquals(DEFAULT_PAIRS, pairs);
        assertTrue(sources.stream().allMatch(source -> source.getKnower().getRealm() != Realm.REALM_UNSPECIFIED));
    }

    @Test
    public void tiersBecomeRealmsAndMortalOrZeroChanceAreSkipped() {
        // 游炁档、真炁档换成境界；凡人档和概率为零的卷不登记；没有牵连的卷概率就是占比。
        var table = new VolumeTable(Map.of("minecraft:pillager", Map.of(
                HumanoidTier.MORTAL, List.of(new VolumeTable.Grant("example:mortal", 1)),
                HumanoidTier.WANDERING_QI, List.of(new VolumeTable.Grant("example:never", 0)),
                HumanoidTier.TRUE_QI, List.of(new VolumeTable.Grant("example:rare", RARE)))));
        List<VolumeSource> sources = HumanoidVolumeSources.sources(table, volume -> List.of());
        assertEquals(1, sources.size());
        var knower = sources.getFirst().getKnower();
        assertEquals("example:rare", sources.getFirst().getVolumeId());
        assertEquals("minecraft:pillager", knower.getEntityType());
        assertEquals(Realm.TRUE_QI, knower.getRealm());
        assertEquals(RARE, knower.getShare(), 0);
    }

    @Test
    public void volumesBroughtByALaterOneCountTowardTheirShare() {
        // 末卷抽中时把前两卷一起带会：前两卷的占比要把这些人算进去；末卷自己不变。
        var table = new VolumeTable(Map.of("minecraft:pillager", Map.of(HumanoidTier.TRUE_QI, List.of(
                new VolumeTable.Grant(FIRST, HALF),
                new VolumeTable.Grant(MIDDLE, HALF),
                new VolumeTable.Grant(LAST, RARE, true)))));
        var shares = HumanoidVolumeSources.sources(table, volume -> switch (volume) {
            case LAST -> List.of(MIDDLE);
            case MIDDLE -> List.of(FIRST);
            default -> List.of();
        }).stream().collect(Collectors.toMap(VolumeSource::getVolumeId, source -> source.getKnower().getShare()));
        // 头一卷：自己抽中一半，没抽中的人里还有一成被带会；中卷要先会头一卷，本来只有四分之一。
        assertEquals(HALF + HALF * RARE, shares.get(FIRST), TOLERANCE);
        assertEquals(HALF * HALF + (1 - HALF * HALF) * RARE, shares.get(MIDDLE), TOLERANCE);
        assertEquals(RARE, shares.get(LAST), TOLERANCE);
    }
}
