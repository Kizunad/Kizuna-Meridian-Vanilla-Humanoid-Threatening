package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.backpack3d.api.NpcEquipment;
import dev.kizuna.backpack3d.item.WearableItems;
import dev.kizuna.meridian.humanoid.server.BirthOutfit;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Slot;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.PatrollingMonster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** 无名生人按身份穿原版盔甲和 BS3D 层上的整套甲：比例照表、胸甲真减伤、掉落照表、读档不变、不复制。 */
public final class BirthOutfitGameTest {
    private static final int SAMPLE = 160;
    private static final int OPT_IN_SAMPLE = 16;
    private static final double SIGMAS = 4;
    private static final double SLACK = 0.01;
    private static final int HITS = 48;
    private static final float STRIKE = 2;
    private static final double ARMORED_SHARE = 0.9;
    private static final double SAME_LOSS = 0.05;
    private static final int TIMEOUT = 400;
    private static final int HURT_BY_PLAYER_TICKS = 100;
    private static final double DROP_RADIUS = 1.5;
    private static final String SURE_DROP = BirthOutfit.TAG_PREFIX + "test_sure_drop";
    private static final String NO_DROP = BirthOutfit.TAG_PREFIX + "test_no_drop";
    private static final String FIXED = "test_fixed";
    private static final String BARE = BirthOutfit.TAG_PREFIX + "test_bare";
    private static final Set<String> CHEST_COVER = Set.of("chest", "abdomen", "left_upper_arm", "right_upper_arm");
    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS,
            EquipmentSlot.FEET};
    /** 伤害观察器只认本类登记的实体，别的用例的命中不记。 */
    private static final Map<UUID, String> HIT_PARTS = new HashMap<>();
    private static boolean observing;

    private record Identity(String outfit, EntityType<? extends Mob> type, HumanoidTier tier, String tag,
                            boolean leader) { }

    @GameTest(maxTicks = TIMEOUT)
    public void eachIdentityWearsArmorInTheTabledShare(GameTestHelper context) {
        // 按身份各生一批，统计胸甲和任一件的比例，落在表算出来的概率附近；只有官兵类才见得到全身披挂。
        var identities = List.of(
                new Identity("villager", EntityTypes.VILLAGER, HumanoidTier.MORTAL, null, false),
                new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false),
                new Identity("village_guard", EntityTypes.VILLAGER, HumanoidTier.WANDERING_QI,
                        HumanoidDuties.GUARD_VILLAGE_TAG, false),
                new Identity("traveler", EntityTypes.WANDERING_TRADER, HumanoidTier.MORTAL, null, false),
                new Identity("bandit", EntityTypes.PILLAGER, HumanoidTier.WANDERING_QI, null, false),
                new Identity("bandit_heavy", EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, null, false),
                new Identity("bandit_captain", EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, null, true),
                new Identity("sorcerer", EntityTypes.EVOKER, HumanoidTier.TRUE_QI, null, false),
                new Identity("witch", EntityTypes.WITCH, HumanoidTier.WANDERING_QI, null, false));
        var table = BirthOutfits.table();
        for (var identity : identities) {
            var outfit = table.find(identity.outfit()).orElseThrow();
            int chest = 0;
            int any = 0;
            int full = 0;
            for (int index = 0; index < SAMPLE; index++) {
                var mob = born(context, identity, new UUID(identity.outfit().hashCode(), index));
                var species = HumanoidSpeciesHooks.claimed(mob).orElseThrow();
                var resolved = table.resolve(BirthOutfits.subject(mob, species, identity.tier()));
                context.assertTrue(resolved.equals(Optional.of(outfit)),
                        identity.outfit() + " 认成了 " + resolved.map(BirthOutfit::id).orElse("无"));
                int worn = worn(mob);
                chest += mob.getItemBySlot(EquipmentSlot.CHEST).isEmpty() ? 0 : 1;
                any += worn > 0 ? 1 : 0;
                full += worn == ARMOR.length ? 1 : 0;
            }
            near(context, identity.outfit() + " 胸甲", chest, outfit.chance(Slot.CHEST));
            near(context, identity.outfit() + " 穿了东西", any, dressedChance(outfit));
            context.assertTrue(identity.outfit().equals("village_guard") || full == 0,
                    identity.outfit() + " 出现了全身披挂");
        }
        context.succeed();
    }

    @GameTest
    public void gametestSpawnsStayBareUnlessOptedIn(GameTestHelper context) {
        // GameTest 里生成的类人默认不随机穿：表里必穿胸甲的头目，没打开关的一件不穿，打了的件件穿上。
        var captain = new Identity("bandit_captain", EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, null, true);
        for (int index = 0; index < OPT_IN_SAMPLE; index++) {
            var bare = create(context, captain, new UUID(45, index));
            bare.removeTag(BirthOutfit.GAMETEST_OPT_IN);
            HumanoidSpeciesBirths.birth(bare, captain.tier());
            context.assertTrue(worn(bare) == 0, "没打开关的测试生人随机穿了盔甲");
            context.assertTrue(worn(born(context, captain, new UUID(46, index))) > 0, "打了开关的头目没穿胸甲");
        }
        context.succeed();
    }

    @GameTest
    public void namedPeopleAndVisitorsAreNotDressedAtRandom(GameTestHelper context) {
        // 同样的真炁村民，无名的有人穿，有名字的、赴约来客一个都不随机穿；带身份标签的照标签穿。
        var martial = new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false);
        int unnamed = 0;
        for (int index = 0; index < SAMPLE; index++) {
            var id = new UUID(41, index);
            unnamed += worn(born(context, martial, id)) > 0 ? 1 : 0;
            var named = create(context, martial, new UUID(42, index));
            named.setCustomName(Component.literal("贺灯草"));
            HumanoidSpeciesBirths.birth(named, HumanoidTier.TRUE_QI);
            context.assertTrue(worn(named) == 0, "有名字的人随机穿了盔甲");
            var visitor = create(context, martial, new UUID(43, index));
            visitor.addTag(HumanoidVisitors.VISITOR);
            HumanoidSpeciesBirths.birth(visitor, HumanoidTier.TRUE_QI);
            context.assertTrue(worn(visitor) == 0, "赴约来客随机穿了盔甲");
        }
        context.assertTrue(unnamed > 0, "对照组的无名村民一个都没穿，用例没测到");
        var tagged = create(context, martial, new UUID(44, 0));
        tagged.setCustomName(Component.literal("渡口账房"));
        tagged.addTag(SURE_DROP);
        HumanoidSpeciesBirths.birth(tagged, HumanoidTier.TRUE_QI);
        context.assertTrue(tagged.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE),
                "带身份标签的有名人物没照标签穿");
        context.succeed();
    }

    @GameTest(maxTicks = TIMEOUT)
    public void chestplateReducesOnlyTheHitsItCovers(GameTestHelper context) {
        // 同样打法各打一批：穿铁胸甲的胸、腹、上臂吃到的比光身的少，别的部位一样多。
        observe();
        var armored = strike(context, NO_DROP, 0);
        var bare = strike(context, BARE, 1);
        int compared = 0;
        for (var part : armored.keySet()) {
            if (!bare.containsKey(part)) {
                continue;
            }
            double with = average(armored.get(part));
            double without = average(bare.get(part));
            if (CHEST_COVER.contains(part)) {
                context.assertTrue(with < without * ARMORED_SHARE, part + " 穿胸甲没有减伤：" + with + " / " + without);
                compared++;
            } else {
                context.assertTrue(Math.abs(with - without) < SAME_LOSS, part + " 不归胸甲管却减了伤：" + with + " / "
                        + without);
            }
        }
        context.assertTrue(compared > 0, "胸甲覆盖的部位一下都没打到，用例没测到");
        context.succeed();
    }

    @GameTest
    public void dropChanceComesFromTheTableAndDropsOnce(GameTestHelper context) {
        // 表里 1 的死后掉且只掉一件；0 的不掉；自然身份的几率是表里写的那个数。
        var player = context.makeMockPlayer(GameType.SURVIVAL);
        var sure = enter(context, SURE_DROP, 2);
        var none = enter(context, NO_DROP, 6);
        context.assertTrue(sure.getDropChances().byEquipment(EquipmentSlot.CHEST) == 1F, "必掉表的几率没写上");
        kill(context, sure, player);
        kill(context, none, player);
        var bandit = new Identity("bandit", EntityTypes.PILLAGER, HumanoidTier.WANDERING_QI, null, false);
        float tabled = (float) BirthOutfits.table().find("bandit").orElseThrow().dropChance();
        boolean checked = false;
        for (int index = 0; index < SAMPLE && !checked; index++) {
            var mob = born(context, bandit, new UUID(51, index));
            for (var slot : ARMOR) {
                if (!mob.getItemBySlot(slot).isEmpty()) {
                    context.assertTrue(mob.getDropChances().byEquipment(slot) == tabled, slot + " 掉落几率不是表里的");
                    checked = true;
                }
            }
        }
        context.assertTrue(checked, "匪徒样本一件都没穿，几率没核到");
        context.runAfterDelay(1, () -> {
            context.assertTrue(chestplates(context, 2) == 1, "必掉的胸甲没掉或掉了不止一件");
            context.assertTrue(chestplates(context, 6) == 0, "不掉的胸甲掉了");
            context.succeed();
        });
    }

    @GameTest
    public void outfitSurvivesReloadAndIsNotReissued(GameTestHelper context) {
        // 读档后穿的还是那几件；脱掉再读档也不补发。
        var mob = enter(context, SURE_DROP, 2);
        var chest = mob.getItemBySlot(EquipmentSlot.CHEST).copy();
        context.assertTrue(chest.is(Items.IRON_CHESTPLATE), "出生没穿上");
        var loaded = reload(context, mob);
        context.assertTrue(ItemStack.matches(chest, loaded.getItemBySlot(EquipmentSlot.CHEST)) && worn(loaded) == 1,
                "读档后穿的变了");
        context.assertTrue(loaded.getDropChances().byEquipment(EquipmentSlot.CHEST) == 1F, "读档后掉落几率丢了");
        loaded.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY);
        var again = reload(context, loaded);
        context.assertTrue(worn(again) == 0, "脱掉以后读档又补发了");
        again.discard();
        context.succeed();
    }

    @GameTest
    public void dressAsFillsEmptySlotsOnceAndAgainOnlyForANewBody(GameTestHelper context) {
        // 剧情人物照身份穿固定一套：测试里不用打开关；已有的槽不动；穿过就记号，脱了、读档都不补；同 UUID 的新实体再穿一次。
        var martial = new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false);
        var id = new UUID(47, 0);
        var mob = create(context, martial, id);
        mob.removeTag(BirthOutfit.GAMETEST_OPT_IN);
        mob.setCustomName(Component.literal("镖头"));
        mob.addTag(SURE_DROP);
        mob.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.GOLDEN_HELMET));
        context.assertFalse(BirthOutfits.dressAs(mob, "no_such_outfit"), "没有的身份也算穿了");
        context.assertTrue(worn(mob) == 1 && !mob.entityTags().contains(BirthOutfits.DRESSED_AS),
                "没有的身份动了装备或记了号");
        context.assertTrue(BirthOutfits.dressAs(mob, FIXED), "固定一套没穿");
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.HEAD).is(Items.GOLDEN_HELMET), "已有的头盔被换掉了");
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE)
                && mob.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS)
                && mob.getItemBySlot(EquipmentSlot.LEGS).isEmpty(), "空槽没照表穿");
        context.assertTrue(mob.getDropChances().byEquipment(EquipmentSlot.CHEST) == 0F, "掉落几率没照表");
        context.assertTrue(mob.entityTags().contains(BirthOutfit.TAG_PREFIX + FIXED)
                && !mob.entityTags().contains(SURE_DROP), "身份标签没换成这一个");
        mob.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY);
        context.assertFalse(BirthOutfits.dressAs(mob, FIXED), "穿过的人又穿了一次");
        var loaded = reload(context, mob);
        context.assertFalse(BirthOutfits.dressAs(loaded, FIXED), "读档后又补发了");
        context.assertTrue(loaded.getItemBySlot(EquipmentSlot.CHEST).isEmpty(), "读档后胸甲回来了");
        loaded.discard();
        var returned = create(context, martial, id);
        returned.removeTag(BirthOutfit.GAMETEST_OPT_IN);
        context.assertTrue(BirthOutfits.dressAs(returned, FIXED)
                && returned.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE), "重新到场的新实体没穿");
        context.succeed();
    }

    @GameTest
    public void everyTabledSetCanBeWornWhole(GameTestHelper context) {
        // 随包和测试的每张表，每种样子、每个候选真穿一遍：几件之间不抢层，一件都不会被退回。
        var martial = new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false);
        int sets = 0;
        for (var outfit : BirthOutfits.table().outfits()) {
            for (var look : outfit.looks()) {
                int widest = look.worn().stream().mapToInt(List::size).max().orElse(0);
                for (int turn = 0; turn < widest; turn++) {
                    int pick = turn;
                    var fixed = look.worn().stream().map(items -> List.of(items.get(pick % items.size()))).toList();
                    var mob = create(context, martial, new UUID(61, sets++));
                    BirthOutfits.wear(mob, new BirthOutfit(outfit.id(), 0, outfit.match(), 0, outfit.wear(),
                            List.of(new BirthOutfit.Look(1, Map.of(), fixed))));
                    context.assertTrue(NpcEquipment.worn(mob).size() == fixed.size(),
                            outfit.id() + " 只穿上了 " + NpcEquipment.worn(mob).size() + " 件：" + fixed);
                }
            }
        }
        context.assertTrue(sets >= 5, "带 worn 的表只核到 " + sets + " 份");
        context.succeed();
    }

    @GameTest
    public void playerKillDropsAtMostOneWornPieceWithTabledWear(GameTestHelper context) {
        // 必掉的表：被玩家打死掉一件，四件里少的正是它，耐久剩两到六成；不是玩家打死的、几率写 0 的都不掉。
        var player = context.makeMockPlayer(GameType.SURVIVAL);
        var killed = layered(context, "test_worn_sure", 1);
        var fallen = layered(context, "test_worn_sure", 4);
        var never = layered(context, "test_worn_never", 7);
        kill(context, killed, player);
        fallen.die(fallen.damageSources().fall());
        fallen.discard();
        kill(context, never, player);
        context.runAfterDelay(1, () -> {
            var drops = gear(context, 1);
            context.assertTrue(drops.size() == 1, "被玩家打死掉了 " + drops.size() + " 件");
            var left = NpcEquipment.worn(killed);
            context.assertTrue(left.size() == 3 && left.stream().noneMatch(piece ->
                    piece.stack().is(drops.getFirst().getItem())), "掉出来的那件还穿在身上");
            double remaining = 1 - drops.getFirst().getDamageValue() / (double) drops.getFirst().getMaxDamage();
            context.assertTrue(remaining >= 0.2 - SLACK && remaining <= 0.6 + SLACK, "掉出来剩的耐久：" + remaining);
            context.assertTrue(gear(context, 4).isEmpty(), "不是玩家打死的也掉了");
            context.assertTrue(gear(context, 7).isEmpty(), "几率写 0 的也掉了");
            context.succeed();
        });
    }

    @GameTest
    public void setReplacesRandomBirthArmorButKeepsGivenPieces(GameTestHelper context) {
        // 出生时随机穿上的胸甲先脱掉再换整套；结构、命令先给的靴子留着；读档还是那一套，脱了不补。
        var martial = new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, SURE_DROP, false);
        var mob = create(context, martial, new UUID(62, 0));
        mob.setItemSlot(EquipmentSlot.FEET, new ItemStack(Items.LEATHER_BOOTS));
        HumanoidSpeciesBirths.birth(mob, HumanoidTier.TRUE_QI);
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE), "出生没穿上胸甲");
        context.assertTrue(BirthOutfits.dressAs(mob, "test_worn_never"), "整套没穿");
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.CHEST).isEmpty(), "随机来的胸甲没脱");
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.FEET).is(Items.LEATHER_BOOTS), "先给的靴子被脱了");
        context.assertTrue(NpcEquipment.worn(mob).size() == 2, "整套穿上了 " + NpcEquipment.worn(mob).size() + " 件");
        var loaded = reload(context, mob);
        context.assertTrue(NpcEquipment.worn(loaded).size() == 2, "读档后整套变了");
        NpcEquipment.clear(loaded);
        context.assertFalse(BirthOutfits.dressAs(loaded, "test_worn_never"), "脱了又补了一套");
        var again = reload(context, loaded);
        context.assertTrue(NpcEquipment.worn(again).isEmpty(), "脱了以后读档又长出来了");
        again.discard();
        context.succeed();
    }

    @GameTest
    public void setSkipsOnlyThePartTakenByGivenArmor(GameTestHelper context) {
        // 命令、结构先给的铁胸甲占着胸口：整套照穿，只有身甲穿不上，不抛异常（互连验收时服务器就崩在这里），胸甲也不动。
        var martial = new Identity("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false);
        var mob = create(context, martial, new UUID(63, 0));
        mob.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
        context.assertTrue(BirthOutfits.dressAs(mob, "test_worn_sure"), "整套没穿");
        context.assertTrue(mob.getItemBySlot(EquipmentSlot.CHEST).is(Items.IRON_CHESTPLATE), "先给的胸甲没了");
        var worn = NpcEquipment.worn(mob);
        context.assertTrue(worn.size() == 3 && worn.stream().noneMatch(piece ->
                piece.layers().contains("armor_body")), "穿上了 " + worn.size() + " 件，该是除身甲外的 3 件");
        mob.discard();
        context.succeed();
    }

    private static Mob layered(GameTestHelper context, String outfit, int x) {
        var mob = enter(context, BirthOutfit.TAG_PREFIX + outfit, x);
        context.assertTrue(!NpcEquipment.worn(mob).isEmpty(), outfit + " 出生没穿上");
        return mob;
    }

    private static List<ItemStack> gear(GameTestHelper context, int x) {
        var center = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(x, 2, 2)));
        return context.getLevel().getEntitiesOfClass(ItemEntity.class, new AABB(center, center).inflate(DROP_RADIUS),
                item -> WearableItems.definition(item.getItem()) != null).stream().map(ItemEntity::getItem).toList();
    }

    private static Map<String, List<Double>> strike(GameTestHelper context, String tag, int lane) {
        var attacker = context.spawn(EntityTypes.ZOMBIE, new BlockPos(lane * 4, 2, 6));
        attacker.setNoAi(true /* noAi */);
        Map<String, List<Double>> losses = new HashMap<>();
        for (int index = 0; index < HITS; index++) {
            var mob = enter(context, tag, lane * 4);
            HIT_PARTS.put(mob.getUUID(), null);
            float before = mob.getHealth();
            mob.hurtServer(context.getLevel(), mob.damageSources().mobAttack(attacker), STRIKE);
            String part = HIT_PARTS.remove(mob.getUUID());
            if (part != null) {
                losses.computeIfAbsent(part, key -> new ArrayList<>()).add((double) (before - mob.getHealth()));
            }
            mob.discard();
        }
        attacker.discard();
        return losses;
    }

    private static void observe() {
        if (observing) {
            return;
        }
        observing = true;
        VanillaDamageFabric.registerDamageObserver(event -> {
            var id = event.target().getUUID();
            if (HIT_PARTS.containsKey(id)) {
                event.input().hit().ifPresent(hit -> HIT_PARTS.put(id, hit.getPartId()));
            }
        });
    }

    private static Mob enter(GameTestHelper context, String tag, int x) {
        var identity = new Identity("tagged", EntityTypes.VILLAGER, HumanoidTier.MORTAL, tag, false);
        var mob = born(context, identity, UUID.randomUUID());
        mob.setPos(Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(x, 2, 2))));
        context.assertTrue(context.getLevel().addFreshEntity(mob), "夹具没有加入世界");
        return mob;
    }

    private static void kill(GameTestHelper context, Mob mob, Player player) {
        mob.setLastHurtByPlayer(player, HURT_BY_PLAYER_TICKS);
        mob.die(mob.damageSources().playerAttack(player));
        mob.discard();
    }

    private static long chestplates(GameTestHelper context, int x) {
        var center = Vec3.atBottomCenterOf(context.absolutePos(new BlockPos(x, 2, 2)));
        return context.getLevel().getEntitiesOfClass(ItemEntity.class, new AABB(center, center).inflate(DROP_RADIUS),
                item -> item.getItem().is(Items.IRON_CHESTPLATE)).stream()
                .mapToInt(item -> item.getItem().getCount())
                .sum();
    }

    private static Mob born(GameTestHelper context, Identity identity, UUID id) {
        var mob = create(context, identity, id);
        HumanoidSpeciesBirths.birth(mob, identity.tier());
        return mob;
    }

    private static Mob create(GameTestHelper context, Identity identity, UUID id) {
        Mob mob = identity.type().create(context.getLevel(), EntitySpawnReason.COMMAND);
        mob.setUUID(id);
        mob.setPos(Vec3.atBottomCenterOf(context.absolutePos(BlockPos.ZERO)));
        mob.setNoAi(true /* noAi */);
        // 本类专测出生穿戴，打开 GameTest 里默认关着的随机穿戴。
        mob.addTag(BirthOutfit.GAMETEST_OPT_IN);
        if (identity.tag() != null) {
            mob.addTag(identity.tag());
        }
        if (identity.leader() && mob instanceof PatrollingMonster patrolling) {
            patrolling.setPatrolLeader(true /* leader */);
        }
        return mob;
    }

    private static <T extends Mob> T reload(GameTestHelper context, T mob) {
        var saved = HumanoidEntityNbt.save(mob);
        mob.discard();
        @SuppressWarnings("unchecked")
        var restored = (T) mob.getType().create(context.getLevel(), EntitySpawnReason.LOAD);
        HumanoidEntityNbt.load(restored, saved);
        context.assertTrue(context.getLevel().addFreshEntity(restored), "读档夹具没有加入世界");
        // 身体是头一回用到时才从存档恢复的；这里先走一遍恢复，读档路径上若补发盔甲才看得出来。
        var species = HumanoidSpecies.fromEntityId(BuiltInRegistries.ENTITY_TYPE.getKey(restored.getType()).toString())
                .orElseThrow();
        HumanoidHealthHost.bodyState(restored, species, HumanoidFabric.now());
        return restored;
    }

    private static int worn(Mob mob) {
        int count = 0;
        for (var slot : ARMOR) {
            count += mob.getItemBySlot(slot).isEmpty() ? 0 : 1;
        }
        return count;
    }

    private static double dressedChance(BirthOutfit outfit) {
        int total = outfit.looks().stream().mapToInt(BirthOutfit.Look::weight).sum();
        int dressed = outfit.looks().stream().filter(look -> !look.pieces().isEmpty())
                .mapToInt(BirthOutfit.Look::weight).sum();
        return dressed / (double) total;
    }

    private static void near(GameTestHelper context, String label, int observed, double expected) {
        double share = observed / (double) SAMPLE;
        double tolerance = SIGMAS * Math.sqrt(expected * (1 - expected) / SAMPLE) + SLACK;
        context.assertTrue(Math.abs(share - expected) <= tolerance,
                label + " 比例 " + share + " 偏离表里的 " + expected + "（容差 " + tolerance + "）");
    }

    private static double average(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }
}
