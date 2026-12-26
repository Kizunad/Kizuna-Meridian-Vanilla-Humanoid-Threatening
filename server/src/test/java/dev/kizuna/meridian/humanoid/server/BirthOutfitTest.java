package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.humanoid.server.BirthOutfit.Look;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Match;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Slot;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Subject;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Table;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Wear;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.WornDrop;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.Test;

import static org.junit.Assert.*;

public final class BirthOutfitTest {
    private static final String VILLAGER = "minecraft:villager";
    private static final String PILLAGER = "minecraft:pillager";
    private static final String GUARD_TAG = "meridian_humanoid.duty.guard_village";
    private static final String LEATHER = "minecraft:leather_chestplate";
    private static final String IRON = "minecraft:iron_chestplate";
    private static final String HELMET = "minecraft:iron_helmet";
    private static final Wear NEW = new Wear(1, 1);
    private static final int SAMPLE = 20000;
    private static final double TOLERANCE = 0.01;

    private static BirthOutfit outfit(String id, int priority, Match match, Look... looks) {
        return new BirthOutfit(id, priority, match, 0.085, NEW, List.of(looks));
    }

    private static Match species(String... ids) {
        return new Match(Set.of(ids), Set.of(), Set.of(), Optional.empty());
    }

    private static Subject subject(int index, String species, HumanoidTier tier, Set<String> tags, boolean leader) {
        return new Subject(new UUID(7, index), species, tier, tags, leader);
    }

    @Test
    public void chestShareFollowsTheLookWeights() {
        var villager = outfit("villager", 0, species(VILLAGER), new Look(90, Map.of()),
                new Look(8, Map.of(Slot.CHEST, List.of(LEATHER))),
                new Look(2, Map.of(Slot.HEAD, List.of(HELMET), Slot.CHEST, List.of(IRON))));
        int chest = 0;
        int head = 0;
        for (int index = 0; index < SAMPLE; index++) {
            var dressed = villager.dress(new UUID(3, index));
            chest += dressed.containsKey(Slot.CHEST) ? 1 : 0;
            head += dressed.containsKey(Slot.HEAD) ? 1 : 0;
        }
        assertEquals(villager.chance(Slot.CHEST), chest / (double) SAMPLE, TOLERANCE);
        assertEquals(villager.chance(Slot.HEAD), head / (double) SAMPLE, TOLERANCE);
        assertEquals(0.10, villager.chance(Slot.CHEST), 1e-9);
    }

    @Test
    public void sameEntityAlwaysGetsTheSamePiecesAndWear() {
        var bandit = new BirthOutfit("bandit", 0, species(PILLAGER), 0.085, new Wear(0.2, 1),
                List.of(new Look(1, Map.of(Slot.CHEST, List.of(LEATHER, IRON)))));
        var entity = new UUID(11, 12);
        assertEquals(bandit.dress(entity), bandit.dress(entity));
        boolean worn = false;
        for (int index = 0; index < 64; index++) {
            double remaining = bandit.dress(new UUID(5, index)).get(Slot.CHEST).remaining();
            assertTrue(remaining >= 0.2 && remaining <= 1);
            worn |= remaining < 0.9;
        }
        assertTrue("新旧区间没有起作用", worn);
    }

    @Test
    public void higherPriorityAndTagsDecideTheIdentity() {
        var plain = outfit("villager", 0, new Match(Set.of(VILLAGER), Set.of(HumanoidTier.MORTAL), Set.of(),
                Optional.empty()), new Look(1, Map.of()));
        var guard = outfit("village_guard", 20, new Match(Set.of(VILLAGER), Set.of(), Set.of(GUARD_TAG),
                Optional.empty()), new Look(1, Map.of(Slot.CHEST, List.of(IRON))));
        var officer = outfit("officer", 0, new Match(Set.of(), Set.of(), Set.of(), Optional.empty()),
                new Look(1, Map.of(Slot.CHEST, List.of(IRON))));
        var captain = outfit("captain", 20, new Match(Set.of(PILLAGER), Set.of(), Set.of(), Optional.of(true)),
                new Look(1, Map.of()));
        var table = new Table(List.of(plain, guard, officer, captain));
        assertEquals(Optional.of(plain), table.resolve(subject(1, VILLAGER, HumanoidTier.MORTAL, Set.of(), false)));
        assertEquals(Optional.of(guard), table.resolve(subject(2, VILLAGER, HumanoidTier.MORTAL, Set.of(GUARD_TAG),
                false)));
        assertEquals(Optional.empty(), table.resolve(subject(3, VILLAGER, HumanoidTier.TRUE_QI, Set.of(), false)));
        assertEquals(Optional.of(officer), table.resolve(subject(4, VILLAGER, HumanoidTier.MORTAL,
                Set.of(BirthOutfit.TAG_PREFIX + "officer"), false)));
        assertEquals(Optional.of(captain), table.resolve(subject(5, PILLAGER, HumanoidTier.MORTAL, Set.of(), true)));
        assertEquals(Optional.empty(), table.resolve(subject(6, PILLAGER, HumanoidTier.MORTAL, Set.of(), false)));
        // 标签写错或指了两个身份都当没指定。
        var both = Set.of(BirthOutfit.TAG_PREFIX + "officer", BirthOutfit.TAG_PREFIX + "village_guard");
        assertEquals(Optional.of(plain), table.resolve(subject(7, VILLAGER, HumanoidTier.MORTAL, both, false)));
    }

    @Test
    public void invalidTablesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new Wear(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Wear(0.8, 0.5));
        assertThrows(IllegalArgumentException.class, () -> new Look(0, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Look(1, Map.of(Slot.CHEST, List.of())));
        assertThrows(IllegalArgumentException.class, () -> new BirthOutfit("Bad-Id", 0, species(VILLAGER), 0.1,
                NEW, List.of(new Look(1, Map.of()))));
        assertThrows(IllegalArgumentException.class, () -> new BirthOutfit("ok", 0, species(VILLAGER), 1.5,
                NEW, List.of(new Look(1, Map.of()))));
        var first = outfit("same", 0, species(VILLAGER), new Look(1, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Table(List.of(first, first)));
    }

    @Test
    public void wornPiecesComeInOrderAndAtMostOneDropsAtTheTabledChance() {
        // 几件照表里的先后穿；整个人只掷一次，中了只有一件，剩余耐久在区间里；一件不剩就不掉。
        var look = new Look(1, Map.of(), List.of(List.of("a:hat", "b:hat"), List.of("a:coat")));
        var outlaw = new BirthOutfit("outlaw", 0, species(), 0, new WornDrop(0.12, 0.2, 0.6), NEW, List.of(look));
        int dropped = 0;
        int first = 0;
        for (int index = 0; index < SAMPLE; index++) {
            var id = new UUID(11, index);
            var worn = outlaw.dressWorn(id);
            assertEquals(2, worn.size());
            assertTrue(worn.getFirst().item().endsWith(":hat"));
            assertEquals("a:coat", worn.getLast().item());
            assertEquals(Optional.empty(), outlaw.dropWorn(id, 0));
            var drop = outlaw.dropWorn(id, 2);
            if (drop.isPresent()) {
                dropped++;
                first += drop.get().index() == 0 ? 1 : 0;
                assertTrue(drop.get().index() < 2);
                assertTrue(drop.get().remaining() >= 0.2 && drop.get().remaining() <= 0.6);
            }
        }
        assertEquals(0.12, dropped / (double) SAMPLE, TOLERANCE);
        assertEquals(0.5, first / (double) dropped, 0.05);
        assertTrue(outlaw.wearsLayers());
        assertTrue(outfit("plain", 0, species(), new Look(1, Map.of())).dropWorn(new UUID(11, 0), 2).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new WornDrop(1.1, 0.2, 0.6));
        assertThrows(IllegalArgumentException.class, () -> new WornDrop(0.1, 0.6, 0.2));
        assertThrows(IllegalArgumentException.class, () -> new Look(1, Map.of(), List.of(List.of())));
    }
}
