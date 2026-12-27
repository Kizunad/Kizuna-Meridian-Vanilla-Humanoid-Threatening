package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.BirthOutfit;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.inventory.MobInventories;
import dev.kizuna.meridian.medical.MedicalCare;
import dev.kizuna.meridian.medical.SelfCare;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** 脱战以后自己治伤：什么时候治、躲到哪、用的是不是自己包里的、谁不会。 */
public final class HumanoidSelfCareGameTest {
    private static final String FIELD = "meridian_humanoid_test:open_field";
    private static final int FLOOR = 9;
    private static final BlockPos SPOT = new BlockPos(2, 1, 4);
    /** 墙在中间，敌人在墙另一头。 */
    private static final int WALL_X = 5;
    private static final BlockPos FOE = new BlockPos(7, 1, 4);
    private static final int MAX_TICKS = 700;
    /** 脱战、躲好、读完一卷，最慢也该完了。 */
    private static final int DONE_BY = 550;
    private static final int LIGHT = 5;
    /** 胸口四十，挨这几下剩四成。 */
    private static final int CHEST_BLOW = 6;
    private static final int CHEST_BLOWS = 4;
    /** 脱战够久再服完一包药，最慢也该完了；再等毒要把人跳死了。 */
    private static final int DOSED_BY = 300;

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void woundedPillagerBandagesFromItsOwnPack(GameTestHelper test) {
        floor(test);
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "bandage", SPOT);
        carry(hurt, "bandage", 2);
        wound(hurt, null, LIGHT);
        test.runAfterDelay(HumanoidSelfCare.CALM_TICKS - 20, () ->
                test.assertFalse(SelfCare.treating(hurt), "刚挨完打就治上了"));
        test.succeedWhen(() -> {
            test.assertTrue(count(hurt, "bandage") == 1, "应当用掉一卷：" + count(hurt, "bandage"));
            test.assertFalse(MedicalCare.stateOf(hurt).isEmpty(), "用掉了却没包上");
        });
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void walkingPillagerStopsBeforeItStartsBandaging(GameTestHelper test) {
        // 一直有路要走：得先站稳再动手，不能刚动手就被自己滑出去的那一步打断。
        floor(test);
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "walking", SPOT);
        carry(hurt, "bandage", 1);
        wound(hurt, null, LIGHT);
        Vec3 near = Vec3.atBottomCenterOf(test.absolutePos(new BlockPos(1, 1, 4)));
        Vec3 far = Vec3.atBottomCenterOf(test.absolutePos(new BlockPos(7, 1, 4)));
        boolean[] was = {false};
        boolean[] walked = {false};
        test.onEachTick(() -> {
            boolean treating = SelfCare.treating(hurt);
            test.assertFalse(was[0] && !treating && count(hurt, "bandage") == 1, "没站稳就动手，刚治就断了");
            was[0] = treating;
            walked[0] |= hurt.getDeltaMovement().horizontalDistance() > 0.05;
            if (!treating && hurt.getNavigation().isDone()) {
                Vec3 goal = hurt.position().distanceTo(near) < hurt.position().distanceTo(far) ? far : near;
                hurt.getNavigation().moveTo(goal.x, goal.y, goal.z, 1);
            }
        });
        test.succeedWhen(() -> {
            test.assertTrue(count(hurt, "bandage") == 0, "绷带没用掉");
            test.assertTrue(walked[0], "人没走起来，测不出站稳");
        });
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void nothingInThePackMeansNoTreatment(GameTestHelper test) {
        floor(test);
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "empty", SPOT);
        wound(hurt, null, LIGHT);
        never(test, hurt, "包里没药还治上了");
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void zombieIgnoresTheBandageItCarries(GameTestHelper test) {
        for (var mindless : List.of(EntityTypes.ZOMBIE, EntityTypes.HUSK, EntityTypes.SKELETON, EntityTypes.ZOMBIE_VILLAGER,
                EntityTypes.ZOMBIFIED_PIGLIN)) {
            test.assertFalse(HumanoidSelfCare.treats(mindless), "没脑子的也会治：" + mindless);
        }
        test.assertTrue(HumanoidSelfCare.treats(EntityTypes.PILLAGER), "掠夺者应当会治");
        floor(test);
        Mob zombie = spawn(test, EntityTypes.HUSK, "husk", SPOT);
        if (MobInventories.supports(zombie)) {
            carry(zombie, "bandage", 1);
        }
        wound(zombie, null, LIGHT);
        never(test, zombie, "僵尸治上伤了");
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void enemyInSightKeepsItsHandsOffTheBandage(GameTestHelper test) {
        floor(test);
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "watched", SPOT);
        carry(hurt, "bandage", 1);
        wound(hurt, foe(test, "watched-foe"), LIGHT);
        never(test, hurt, "敌人就在跟前还治上了");
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void hitDuringTreatmentInterruptsAndWastesNothing(GameTestHelper test) {
        floor(test);
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "interrupted", SPOT);
        carry(hurt, "bandage", 1);
        wound(hurt, null, LIGHT);
        boolean[] struck = {false};
        test.onEachTick(() -> {
            if (!struck[0] && SelfCare.treating(hurt)) {
                struck[0] = true;
                wound(hurt, null, 1);
                test.assertFalse(SelfCare.treating(hurt), "挨打没停手");
                test.assertTrue(count(hurt, "bandage") == 1, "打断扣了绷带");
                test.runAfterDelay(HumanoidSelfCare.CALM_TICKS - 20, () -> {
                    test.assertFalse(SelfCare.treating(hurt), "刚被打断又治上了");
                    test.assertTrue(count(hurt, "bandage") == 1, "打断以后绷带少了");
                    test.succeed();
                });
            }
        });
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void poisonedPillagerStopsToTakeTheAntidote(GameTestHelper test) {
        // 毒一直在跳：带解毒散的等脱战够久就服药、解毒；没带的不会因此被当成脱战去包扎。
        floor(test);
        Mob cured = spawn(test, EntityTypes.PILLAGER, "antidote", SPOT);
        carry(cured, "antidote_powder", 1);
        cured.addEffect(new MobEffectInstance(MobEffects.POISON, MAX_TICKS * 2));
        Mob bare = spawn(test, EntityTypes.PILLAGER, "no-antidote", new BlockPos(6, 1, 4));
        carry(bare, "bandage", 1);
        bare.addEffect(new MobEffectInstance(MobEffects.POISON, MAX_TICKS * 2));
        test.onEachTick(() -> test.assertFalse(SelfCare.treating(bare), "毒还在发作就包扎，只会一直被打断"));
        test.runAfterDelay(DOSED_BY, () -> {
            test.assertTrue(bare.isAlive() && cured.isAlive(), "人没了，测不出来");
            test.assertFalse(cured.hasEffect(MobEffects.POISON), "带着解毒散没解毒");
            test.assertTrue(count(cured, "antidote_powder") == 0, "解了毒没少一包药");
            test.assertTrue(bare.hasEffect(MobEffects.POISON), "没药的毒自己没了，测不出来");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD, maxTicks = MAX_TICKS)
    public void badlyHurtTreatsOutOfTheEnemysSight(GameTestHelper test) {
        floor(test);
        for (int z = 2; z <= 6; z++) {
            for (int y = 1; y <= 3; y++) {
                test.setBlock(new BlockPos(WALL_X, y, z), Blocks.STONE);
            }
        }
        // 从墙头外、敌人看得见的地方出发；再靠里一格视线就擦着墙角了。
        Mob hurt = spawn(test, EntityTypes.PILLAGER, "cover", new BlockPos(WALL_X, 1, 0));
        LivingEntity foe = foe(test, "cover-foe");
        carry(hurt, "bandage", 2);
        test.assertFalse(HumanoidSelfCare.hidden(test.getLevel(), foe, hurt.getEyePosition()), "起点就看不见，测不出躲");
        // 只打胸口：总血还剩大半，也算伤重。
        for (int blow = 0; blow < CHEST_BLOWS; blow++) {
            wound(hurt, foe, CHEST_BLOW);
        }
        test.assertTrue(hurt.getHealth() > hurt.getMaxHealth() * 0.6F, "总血掉多了，测不出只看胸口：" + hurt.getHealth());
        test.assertTrue(HumanoidSelfCare.foe(hurt).orElse(null) == foe, "没记住是谁打的");
        test.onEachTick(() -> {
            if (SelfCare.treating(hurt)) {
                test.assertTrue(HumanoidSelfCare.hidden(test.getLevel(), foe, hurt.getEyePosition()),
                        "在敌人眼皮底下治：" + test.relativePos(hurt.blockPosition()));
                test.succeed();
            }
        });
    }

    @GameTest(structure = FIELD)
    public void birthKitsComeOnlyFromTheTable(GameTestHelper test) {
        floor(test);
        int supplied = 0;
        for (int i = 0; i < 40; i++) {
            Mob pillager = born(test, EntityTypes.PILLAGER, "kit-" + i, true);
            supplied += count(pillager, "cloth_strip") > 0 ? 1 : 0;
            test.assertTrue(count(pillager, "bandage") == 0, "掠夺者的表里没有绷带");
            pillager.discard();
        }
        // 表上写五成，四十个里一个没有或人人都有，概率都不到万亿分之一。
        test.assertTrue(supplied > 0 && supplied < 40, "带布条的个数不对：" + supplied);
        Mob bare = born(test, EntityTypes.PILLAGER, "kit-bare", false);
        test.assertTrue(count(bare, "cloth_strip") == 0, "没开出生发放还带了布条");
        bare.discard();
        test.succeed();
    }

    /** 到最晚该治完的时候都没治过，才算过。 */
    private static void never(GameTestHelper test, Mob mob, String message) {
        test.onEachTick(() -> test.assertFalse(SelfCare.treating(mob), message));
        test.runAfterDelay(DONE_BY, () -> {
            test.assertTrue(mob.isAlive(), "人没了，测不出来");
            test.assertTrue(MedicalCare.stateOf(mob).isEmpty(), message);
            test.succeed();
        });
    }

    /** 胸口挨一下。 */
    private static void wound(Mob mob, LivingEntity attacker, double hp) {
        var source = attacker == null ? mob.level().damageSources().generic()
                : mob.level().damageSources().mobAttack(attacker);
        VanillaDamageFabric.damageDirect(new VanillaDamageFabric.DirectDamage(mob, source, "chest", hp)).orElseThrow();
    }

    private static ItemStack medical(String path, int count) {
        return new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.fromNamespaceAndPath("meridian_medical", path)), count);
    }

    private static void carry(Mob mob, String path, int count) {
        MobInventories.inventory(mob).insert(medical(path, count));
    }

    private static int count(Mob mob, String path) {
        var item = medical(path, 1).getItem();
        return item == Items.AIR ? -1 : MobInventories.inventory(mob).snapshot().stream()
                .filter(stack -> stack.is(item)).mapToInt(ItemStack::getCount).sum();
    }

    private static void floor(GameTestHelper test) {
        for (int x = 0; x < FLOOR; x++) {
            for (int z = 0; z < FLOOR; z++) {
                test.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
        }
    }

    /** 站着不动、不还手的人。 */
    private static Mob foe(GameTestHelper test, String name) {
        Mob foe = spawn(test, EntityTypes.VINDICATOR, name, FOE);
        foe.setNoAi(true);
        return foe;
    }

    private static Mob born(GameTestHelper test, EntityType<? extends Mob> type, String name, boolean supplied) {
        Mob mob = type.create(test.getLevel(), EntitySpawnReason.COMMAND);
        mob.setUUID(UUID.nameUUIDFromBytes(("self-care/" + name).getBytes(StandardCharsets.UTF_8)));
        if (supplied) {
            mob.addTag(BirthOutfit.GAMETEST_OPT_IN);
        }
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(SPOT));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        HumanoidSpeciesBirths.birth(mob, HumanoidTier.MORTAL);
        return mob;
    }

    private static Mob spawn(GameTestHelper test, EntityType<? extends Mob> type, String name, BlockPos spot) {
        Mob mob = born(test, type, name, false);
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(spot));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        mob.setPersistenceRequired();
        test.assertTrue(test.getLevel().addFreshEntity(mob), "实体没加进世界：" + name);
        mob.setOnGround(true);
        return mob;
    }
}
