package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.EscapeConfig;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

/**
 * 第二刀脱困：船里有目标就下来；关在石室里、目标在墙外，只拆通往目标那一列（最多两块）；黑曜石、箱子不拆；
 * mobGriefing 关掉不拆；自己被围住的绕过一次还过不去就拆；目标在屋里、自己在外面的，绕一次进不去就拆墙进（用户 12-11 定），黑曜石、方块实体、和平难度、mobGriefing 关掉、开关关掉、目标在高台或深坑里不拆；原版清掉攻击者不算又挨打；行商有目标一样拆（用户 12-10 定）；凡人、被捆住的不拆；全服每 tick 开拆数不超预算。
 */
public final class HumanoidEscapeGameTest {
    private static final String FIELD = "meridian_humanoid_test:open_field";
    private static final BlockPos CELL = new BlockPos(2, 1, 2);
    private static final BlockPos FOE = new BlockPos(6, 1, 2);
    private static final int FLOOR_X = 8;
    private static final int FLOOR_Z = 10;
    private static final int DIG_TICKS = 300;
    private static final int LONG_TICKS = 600;
    private static final int BREACH_TICKS = 800;
    private static final int LONG_FLOOR_Z = 24;
    private static final BlockPos ROOM = new BlockPos(5, 1, 8);
    private static final BlockPos PEN_START = new BlockPos(2, 1, 8);
    private static final int PEN_NOTCH = 4;
    private static final int PEN_EAST = 4;
    private static final int PEN_SOUTH = 7;
    private static final int DIG_UNDER_WAY = 20;
    private static final int SETTLE = 3;
    /** 头每 tick 转 10 度，身子要等头停稳再跟上：背对着墙开拆，这么多 tick 以内也该转正了。 */
    private static final int TURN_TICKS = 45;
    private static final float FACING_DEGREES = 30;
    private static final int FORGET_TICKS = 60;

    @GameTest(structure = FIELD, maxTicks = DIG_TICKS + 40)
    public void walledPillagerDigsOnlyTowardFoe(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob prisoner = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "dig-pillager", CELL);
        Mob foe = foe(test, "dig-foe", FOE);
        prisoner.setTarget(foe);
        stuck(prisoner);
        test.assertTrue(HumanoidEscape.digging(prisoner), "关在石室里、目标在墙外没开始拆");
        BlockPos east = CELL.east();
        test.runAfterDelay(DIG_TICKS, () -> {
            test.assertTrue(test.getBlockState(east).isAir() && test.getBlockState(east.above()).isAir(),
                    "朝目标那一列没拆开");
            int others = 0;
            for (BlockPos wall : ring(CELL)) {
                if (!wall.equals(east) && test.getBlockState(wall).isAir()) {
                    others++;
                }
                if (!wall.above().equals(east.above()) && test.getBlockState(wall.above()).isAir()) {
                    others++;
                }
            }
            test.assertTrue(others == 0, "拆了不在通往目标那条线上的方块：" + others);
            // 拆掉几块是全服合计，同批别的测试也在拆，只数自己这间的。
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    test.assertFalse(test.getBlockState(CELL.offset(dx, 2, dz)).isAir(), "拆了顶上的方块");
                }
            }
            System.out.println("HUMANOID_TEST_OK walled_pillager_digs_only_toward_foe");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD)
    public void obsidianAndChestAreNotDug(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.OBSIDIAN, Blocks.OBSIDIAN);
        Mob first = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, "obsidian-vindicator", CELL);
        BlockPos second = new BlockPos(2, 1, 7);
        cell(test, second, Blocks.STONE, Blocks.STONE);
        test.setBlock(second.east(), Blocks.CHEST);
        test.setBlock(second.east().above(), Blocks.STONE);
        Mob other = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, "chest-vindicator", second);
        first.setTarget(foe(test, "obsidian-foe", FOE));
        other.setTarget(foe(test, "chest-foe", new BlockPos(6, 1, 7)));
        stuck(first);
        stuck(other);
        test.assertFalse(HumanoidEscape.digging(first), "黑曜石墙开始拆了");
        test.assertFalse(HumanoidEscape.digging(other), "挡路那一列里有箱子还开始拆了");
        System.out.println("HUMANOID_TEST_OK obsidian_and_chest_are_not_dug");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void noGriefingNoDigging(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob prisoner = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "griefing-pillager", CELL);
        prisoner.setTarget(foe(test, "griefing-foe", FOE));
        var rules = test.getLevel().getGameRules();
        boolean before = rules.get(GameRules.MOB_GRIEFING);
        // 同一 tick 里关、判、复原，不影响同批别的测试。
        rules.set(GameRules.MOB_GRIEFING, false, test.getLevel().getServer());
        try {
            stuck(prisoner);
        } finally {
            rules.set(GameRules.MOB_GRIEFING, before, test.getLevel().getServer());
        }
        test.assertFalse(HumanoidEscape.digging(prisoner), "mobGriefing 关掉还开始拆了");
        System.out.println("HUMANOID_TEST_OK no_griefing_no_digging");
        test.succeed();
    }

    @GameTest(structure = FIELD, maxTicks = LONG_TICKS + 40)
    public void enclosedVindicatorDetoursThenDigsOut(GameTestHelper test) {
        // L 形围栏，目标站在窄道东墙外：先绕去南头的耳房，绕不过，再拆一列出来。
        longFloor(test);
        List<BlockPos> walls = pen(test);
        Mob prisoner = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, "pen-vindicator", PEN_START);
        // 不带功法，免得它退开拉距离，先绕的起点就不固定了。
        HumanoidWayfarerTestSupport.clearKnownTechniques(prisoner);
        prisoner.setTarget(quarry(test, "pen-foe", PEN_START.east(4)));
        double middle = prisoner.getZ();
        long detours = HumanoidEscape.stats().detours();
        stuck(prisoner);
        test.assertTrue(HumanoidEscape.stats().detours() == detours + 1 && !HumanoidEscape.digging(prisoner),
                "耳房走得到却没先绕");
        boolean[] seen = new boolean[3];
        Facing facing = new Facing(test, prisoner);
        test.onEachTick(() -> {
            facing.tick();
            if (!seen[1]) {
                seen[0] |= prisoner.getZ() - middle > PEN_NOTCH;
                seen[1] = HumanoidEscape.digging(prisoner);
                test.assertTrue(seen[0] || !seen[1], "没走到耳房就拆了，位置：" + test.relativeVec(prisoner.position()));
            }
            // 出来以后会打死目标、到处走动，所以记下走出过就行。
            seen[2] |= prisoner.getX() > test.absolutePos(PEN_START).getX() + 2 && prisoner.getZ() - middle < PEN_NOTCH;
        });
        test.runAfterDelay(LONG_TICKS, () -> {
            test.assertTrue(seen[0], "没绕去耳房");
            test.assertTrue(seen[1], "绕不过也没拆");
            test.assertTrue(facing.checked, "拆的时间太短，没核到朝向");
            long opened = walls.stream().filter(wall -> test.getBlockState(wall).isAir()).count();
            test.assertTrue(opened == 2, "应当只拆一列两块，拆了：" + opened);
            test.assertTrue(seen[2], "拆开了没出来，位置：" + test.relativeVec(prisoner.position()));
            System.out.println("HUMANOID_TEST_OK enclosed_vindicator_detours_then_digs_out");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD, maxTicks = BREACH_TICKS + 40)
    public void freeVindicatorDetoursThenBreaches(GameTestHelper test) {
        // 目标在屋里、自己在外面走得动：默认先绕一次，还进不去就拆墙进去，打到目标。
        Mob hunter = outsider(test, "breach-vindicator", Blocks.STONE);
        Mob foe = (Mob) hunter.getTarget();
        boolean[] seen = new boolean[3];
        Facing facing = new Facing(test, hunter);
        test.onEachTick(() -> {
            facing.tick();
            seen[0] |= HumanoidEscape.detouring(hunter);
            boolean digging = HumanoidEscape.digging(hunter);
            test.assertTrue(seen[0] || !digging, "没绕就拆了");
            seen[1] |= digging;
            seen[2] |= !foe.isAlive() || foe.getHealth() < foe.getMaxHealth();
        });
        test.runAfterDelay(BREACH_TICKS, () -> {
            test.assertTrue(seen[0], "没先绕");
            test.assertTrue(seen[1], "绕过还进不去却没拆墙");
            test.assertTrue(facing.checked, "拆的时间太短，没核到朝向");
            long opened = ring(ROOM).stream().filter(wall -> test.getBlockState(wall).isAir()).count();
            test.assertTrue(opened >= 1, "墙没拆开");
            test.assertTrue(seen[2], "拆开了没打到屋里的目标，位置：" + test.relativeVec(hunter.position()));
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    test.assertFalse(test.getBlockState(ROOM.offset(dx, 2, dz)).isAir(), "拆了屋顶");
                }
            }
            System.out.println("HUMANOID_TEST_OK free_vindicator_detours_then_breaches");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD)
    public void huggingTheWallWithinReachStillCountsAsStuck(GameTestHelper test) {
        // 贴着墙站、离屋里的目标不到 stuck.close_enough 格：隔着墙打不着，照样得算卡住去绕，
        // 不能因为离得近就当成到了。原版 AI 把卫道士推到墙边哪一格是随机的，这里直接放到最近那格。
        Mob hunter = outsider(test, "hugging-vindicator", Blocks.STONE);
        hunter.getNavigation().stop();
        standAt(test, hunter, ROOM.west(2));
        test.assertTrue(hunter.distanceTo(hunter.getTarget()) <= HumanoidEscape.config().closeEnough(),
                "起点应在 close_enough 以内");
        test.assertFalse(hunter.hasLineOfSight(hunter.getTarget()), "起点应隔着墙看不见目标");
        detourOnce(test, hunter);
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachSwitchOffOnlyDetours(GameTestHelper test) {
        Mob hunter = outsider(test, "switch-vindicator", Blocks.STONE);
        detourOnce(test, hunter);
        EscapeConfig before = HumanoidEscape.config();
        // 同一 tick 里换、判、复原，不影响同批别的测试。
        HumanoidEscape.configure(withoutBreach(before));
        try {
            stuckAgain(hunter);
        } finally {
            HumanoidEscape.configure(before);
        }
        test.assertFalse(HumanoidEscape.digging(hunter), "breach_to_target 关掉了，自己没被围住还拆");
        test.assertTrue(HumanoidEscape.detouring(hunter), "关掉以后没接着绕");
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_switch_off_only_detours");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachLeavesObsidian(GameTestHelper test) {
        Mob hunter = outsider(test, "breach-obsidian", Blocks.OBSIDIAN);
        detourOnce(test, hunter);
        stuckAgain(hunter);
        test.assertFalse(HumanoidEscape.digging(hunter), "拆了黑曜石墙");
        // 换成石头就拆：前面不拆是因为黑曜石。
        cell(test, ROOM, Blocks.STONE, Blocks.STONE);
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_leaves_obsidian");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachLeavesBlockEntities(GameTestHelper test) {
        Mob hunter = outsider(test, "breach-chest", Blocks.STONE);
        detourOnce(test, hunter);
        for (Block block : List.of(Blocks.CHEST, Blocks.FURNACE)) {
            test.setBlock(ROOM.west(), block);
            stuckAgain(hunter);
            test.assertFalse(HumanoidEscape.digging(hunter), "挡路那一列有方块实体还拆：" + block);
        }
        test.setBlock(ROOM.west(), Blocks.STONE);
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_leaves_block_entities");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachStopsInPeaceful(GameTestHelper test) {
        Mob hunter = outsider(test, "breach-peaceful", Blocks.STONE);
        detourOnce(test, hunter);
        var server = test.getLevel().getServer();
        Difficulty before = test.getLevel().getDifficulty();
        // 同一 tick 里改、判、复原，怪物还来不及因和平消失。
        server.setDifficulty(Difficulty.PEACEFUL, true);
        try {
            test.assertTrue(test.getLevel().getDifficulty() == Difficulty.PEACEFUL, "难度没改成和平");
            stuckAgain(hunter);
        } finally {
            server.setDifficulty(before, true);
        }
        test.assertFalse(HumanoidEscape.digging(hunter), "和平难度还拆墙");
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_stops_in_peaceful");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachStopsWithoutGriefing(GameTestHelper test) {
        Mob hunter = outsider(test, "breach-griefing", Blocks.STONE);
        detourOnce(test, hunter);
        var rules = test.getLevel().getGameRules();
        boolean before = rules.get(GameRules.MOB_GRIEFING);
        rules.set(GameRules.MOB_GRIEFING, false, test.getLevel().getServer());
        try {
            stuckAgain(hunter);
        } finally {
            rules.set(GameRules.MOB_GRIEFING, before, test.getLevel().getServer());
        }
        test.assertFalse(HumanoidEscape.digging(hunter), "mobGriefing 关掉还拆墙");
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_stops_without_griefing");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachLeavesWallsUnderHighFoe(GameTestHelper test) {
        // 目标站在三格高的台子上，没有路上去：拆台脚也上不去，只绕不拆。台子削到两格（默认上限）就拆。
        Mob hunter = outsider(test, "breach-high", Blocks.STONE);
        Mob foe = (Mob) hunter.getTarget();
        test.setBlock(ROOM, Blocks.STONE);
        test.setBlock(ROOM.above(), Blocks.STONE);
        standAt(test, foe, ROOM.above(3));
        // 台上的目标看得见，绕路不接管大脑，所以这里先不看是不是在绕。
        stuck(hunter);
        test.assertFalse(HumanoidEscape.digging(hunter), "没绕就拆了");
        stuckAgain(hunter);
        test.assertFalse(HumanoidEscape.digging(hunter), "目标在高台上，拆了台脚");
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                test.setBlock(ROOM.offset(dx, 2, dz), Blocks.AIR);
            }
        }
        standAt(test, foe, ROOM.above(2));
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_leaves_walls_under_high_foe");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void breachLeavesWallsOverDeepFoe(GameTestHelper test) {
        // 目标在墙后五格深的地方：脚边这堵墙不在通往它的连线上，不拆。回到同一层就拆。
        Mob hunter = outsider(test, "breach-deep", Blocks.STONE);
        Mob foe = (Mob) hunter.getTarget();
        stuck(hunter);
        standAt(test, foe, ROOM.below(5));
        stuckAgain(hunter);
        test.assertFalse(HumanoidEscape.digging(hunter), "目标在很深的地方，拆了旁边的墙");
        standAt(test, foe, ROOM);
        breachesNow(test, hunter);
        System.out.println("HUMANOID_TEST_OK breach_leaves_walls_over_deep_foe");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void enclosedDigsOutEvenIfFoeIsHigh(GameTestHelper test) {
        // 自己关在石室里的先出来再说，不看目标多高。
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob prisoner = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "high-pillager", CELL);
        prisoner.setTarget(foe(test, "high-foe", FOE.above(5)));
        stuck(prisoner);
        test.assertTrue(HumanoidEscape.digging(prisoner), "自己被围住、目标在高处，没拆出来");
        System.out.println("HUMANOID_TEST_OK enclosed_digs_out_even_if_foe_is_high");
        test.succeed();
    }

    @GameTest(structure = FIELD, maxTicks = FORGET_TICKS)
    public void forgottenAttackerDoesNotStopDig(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob prisoner = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, "forget-vindicator", CELL);
        Mob foe = foe(test, "forget-foe", FOE);
        prisoner.setTarget(foe);
        prisoner.setLastHurtByMob(foe);
        stuck(prisoner);
        test.assertTrue(HumanoidEscape.digging(prisoner), "关在石室里没开始拆");
        test.runAfterDelay(DIG_UNDER_WAY, () -> {
            test.assertTrue(HumanoidEscape.digging(prisoner), "没拆完就停了");
            // 原版 100 tick 后就是这样清的：攻击者置空，挨打时刻改成当前 tick。
            prisoner.setLastHurtByMob(null);
        });
        test.runAfterDelay(DIG_UNDER_WAY + SETTLE, () -> {
            test.assertTrue(HumanoidEscape.digging(prisoner), "攻击者过期被当成又挨打，收手了");
            prisoner.setLastHurtByMob(foe);
        });
        test.runAfterDelay(DIG_UNDER_WAY + SETTLE * 2, () -> {
            test.assertFalse(HumanoidEscape.digging(prisoner), "真的又挨打了还在拆");
            System.out.println("HUMANOID_TEST_OK forgotten_attacker_does_not_stop_dig");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD)
    public void traderWithFoeAlsoDigs(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.OAK_PLANKS, Blocks.OAK_PLANKS);
        Mob trader = spawn(test, EntityTypes.WANDERING_TRADER, HumanoidTier.WANDERING_QI, "dig-trader", CELL);
        trader.setTarget(foe(test, "trader-foe", FOE));
        stuck(trader);
        test.assertTrue(HumanoidEscape.digging(trader), "行商有目标、被关住没开始拆");
        System.out.println("HUMANOID_TEST_OK trader_with_foe_also_digs");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void mortalAndRestrainedDoNotDig(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob mortal = spawn(test, EntityTypes.PILLAGER, HumanoidTier.MORTAL, "mortal-pillager", CELL);
        BlockPos second = new BlockPos(2, 1, 7);
        cell(test, second, Blocks.STONE, Blocks.STONE);
        Mob bound = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "bound-pillager", second);
        bound.addTag(HumanoidEscape.RESTRAINED_TAG);
        mortal.setTarget(foe(test, "mortal-foe", FOE));
        bound.setTarget(foe(test, "bound-foe", new BlockPos(6, 1, 7)));
        stuck(mortal);
        stuck(bound);
        test.assertFalse(HumanoidEscape.digging(mortal), "凡人开始拆了");
        test.assertFalse(HumanoidEscape.digging(bound), "被捆住的开始拆了");
        System.out.println("HUMANOID_TEST_OK mortal_and_restrained_do_not_dig");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void boatedFoeHunterGetsOut(GameTestHelper test) {
        floor(test);
        BlockPos spot = new BlockPos(3, 1, 3);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.WANDERING_QI, "boat-hunter", spot);
        Mob idle = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.WANDERING_QI, "boat-idle", new BlockPos(3, 1, 7));
        Boat first = boat(test, spot);
        Boat second = boat(test, new BlockPos(3, 1, 7));
        test.assertTrue(hunter.startRiding(first, true, false) && idle.startRiding(second, true, false), "没坐进船");
        hunter.setTarget(foe(test, "boat-foe", new BlockPos(6, 1, 3)));
        HumanoidEscape.checkNow(hunter);
        HumanoidEscape.checkNow(idle);
        test.assertFalse(hunter.isPassenger(), "有目标还坐在船里");
        test.assertTrue(idle.isPassenger(), "没目标也下船了");
        System.out.println("HUMANOID_TEST_OK boated_foe_hunter_gets_out");
        test.succeed();
    }

    @GameTest(structure = FIELD)
    public void globalBudgetCapsDigStarts(GameTestHelper test) {
        floor(test);
        var mobs = new ArrayList<Mob>();
        for (int index = 0; index < 4; index++) {
            BlockPos spot = new BlockPos(2, 1, 2 + index * 2);
            cell(test, spot, Blocks.STONE, Blocks.STONE);
            Mob mob = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "budget-" + index, spot);
            mob.setTarget(foe(test, "budget-foe-" + index, new BlockPos(6, 1, 2 + index * 2)));
            mobs.add(mob);
        }
        long started = HumanoidEscape.stats().digsStarted();
        HumanoidEscape.resetBudget();
        for (int round = 0; round <= HumanoidEscape.config().stuckChecks(); round++) {
            mobs.forEach(HumanoidEscape::checkNow);
        }
        long now = HumanoidEscape.stats().digsStarted() - started;
        test.assertTrue(now <= HumanoidEscape.config().globalBudgetPerTick(),
                "同一 tick 开拆数超过全服预算：" + now);
        test.assertTrue(now > 0, "一个都没开拆");
        System.out.println("HUMANOID_TEST_OK global_budget_caps_dig_starts");
        test.succeed();
    }

    /** 目标关在小屋里，卫道士站在屋外三格，四面走得动。 */
    private static Mob outsider(GameTestHelper test, String name, Block walls) {
        longFloor(test);
        cell(test, ROOM, walls, walls);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, name, ROOM.west(3));
        // 不带功法，免得它退开拉距离，绕路的起点就不固定了。
        HumanoidWayfarerTestSupport.clearKnownTechniques(hunter);
        hunter.setTarget(quarry(test, name + "-foe", ROOM));
        return hunter;
    }

    private static void standAt(GameTestHelper test, Mob mob, BlockPos spot) {
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(spot));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
    }

    private static void detourOnce(GameTestHelper test, Mob hunter) {
        stuck(hunter);
        test.assertTrue(HumanoidEscape.detouring(hunter) && !HumanoidEscape.digging(hunter), "外面走得动却没先绕");
    }

    private static void stuckAgain(Mob hunter) {
        // 绕过一趟还在原地：停掉没走完的路，再判一次卡住。
        hunter.getNavigation().stop();
        stuck(hunter);
    }

    private static void breachesNow(GameTestHelper test, Mob hunter) {
        // 对照：同一只、同一处，条件放开就拆，说明前面不拆是规矩拦的。
        stuckAgain(hunter);
        test.assertTrue(HumanoidEscape.digging(hunter), "条件放开了还不拆");
    }

    private static EscapeConfig withoutBreach(EscapeConfig base) {
        return new EscapeConfig(base.recentHurtTicks(), base.checkIntervalTicks(), base.stuckDistance(), base.stuckChecks(),
                base.stuckCacheTicks(), base.closeEnough(), base.detourAngleDegrees(), base.detourDistance(),
                base.maxProbeBlocks(), base.maxBlocksPerColumn(), base.wattsPerHardness(), base.swingTicks(),
                base.toolMultiplier(), false, base.breachMaxRise(), base.perMobCooldownTicks(), base.globalBudgetPerTick());
    }

    private static void longFloor(GameTestHelper test) {
        for (int x = 0; x < FLOOR_X; x++) {
            for (int z = 0; z < LONG_FLOOR_Z; z++) {
                test.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
        }
    }

    /** L 形围栏，两格高，不封顶；返回所有墙块。窄道东墙外就是目标，南头拐进耳房，哪里都走不出去。 */
    private static List<BlockPos> pen(GameTestHelper test) {
        var walls = new ArrayList<BlockPos>();
        for (int x = -1; x <= PEN_EAST; x++) {
            for (int z = -2; z <= PEN_SOUTH; z++) {
                boolean corridor = x <= 1 && (x != 0 || z == -2);
                boolean room = x >= 1 && (z == PEN_NOTCH || x == PEN_EAST);
                if (z == PEN_SOUTH || (z <= PEN_NOTCH || x == -1) && corridor || z >= PEN_NOTCH && room) {
                    walls.add(PEN_START.offset(x, 0, z));
                    walls.add(PEN_START.offset(x, 1, z));
                }
            }
        }
        walls.forEach(wall -> test.setBlock(wall, Blocks.STONE));
        return walls;
    }

    private static Mob quarry(GameTestHelper test, String name, BlockPos spot) {
        // 站着不动的凡人村民，卫道士会一直追。
        Mob quarry = spawn(test, EntityTypes.VILLAGER, HumanoidTier.MORTAL, name, spot);
        quarry.setNoAi(true);
        return quarry;
    }

    private static void stuck(Mob mob) {
        // 不挪窝连看 stuck.checks + 1 次：第一次记位置，之后每次记一次失败。
        HumanoidEscape.resetBudget();
        for (int round = 0; round <= HumanoidEscape.config().stuckChecks(); round++) {
            HumanoidEscape.checkNow(mob);
        }
    }

    private static void floor(GameTestHelper test) {
        for (int x = 0; x < FLOOR_X; x++) {
            for (int z = 0; z < FLOOR_Z; z++) {
                test.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
        }
    }

    private static List<BlockPos> ring(BlockPos center) {
        var ring = new ArrayList<BlockPos>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) {
                    ring.add(center.offset(dx, 0, dz));
                }
            }
        }
        return ring;
    }

    private static void cell(GameTestHelper test, BlockPos center, Block walls, Block roof) {
        // 一格见方、两格高的封闭小室：四周八格、两层，顶上盖住，绕不出去。
        for (BlockPos wall : ring(center)) {
            test.setBlock(wall, walls);
            test.setBlock(wall.above(), walls);
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                test.setBlock(center.offset(dx, 2, dz), roof);
            }
        }
    }

    private static Mob foe(GameTestHelper test, String name, BlockPos spot) {
        // 墙外站着不动的凡人卫道士当目标。
        Mob foe = spawn(test, EntityTypes.VINDICATOR, HumanoidTier.MORTAL, name, spot);
        foe.setNoAi(true);
        return foe;
    }

    private static Boat boat(GameTestHelper test, BlockPos spot) {
        Boat boat = EntityTypes.OAK_BOAT.create(test.getLevel(), EntitySpawnReason.COMMAND);
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(spot));
        boat.snapTo(position.x, position.y, position.z, 0, 0);
        test.getLevel().addFreshEntity(boat);
        return boat;
    }

    private static <T extends Mob> T spawn(GameTestHelper test, EntityType<T> type, HumanoidTier tier, String name,
                                          BlockPos relative) {
        T mob = type.create(test.getLevel(), EntitySpawnReason.COMMAND);
        UUID id = UUID.nameUUIDFromBytes(("escape/" + name).getBytes(StandardCharsets.UTF_8));
        mob.setUUID(id);
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(relative));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, tier);
        test.assertTrue(test.getLevel().addFreshEntity(mob), "实体没加进世界：" + name);
        // 同一 tick 就要判的测试等不到落地，原版导航只给站在地上的算路。
        mob.setOnGround(true);
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }

    /** 拆的时候脸和身子都得朝着那一块，不能背对着墙挥手。 */
    private static final class Facing {
        private final GameTestHelper test;
        private final Mob mob;
        private int digging;
        private boolean checked;

        private Facing(GameTestHelper test, Mob mob) {
            this.test = test;
            this.mob = mob;
        }

        private void tick() {
            var target = HumanoidEscape.digTarget(mob);
            if (target.isEmpty()) {
                digging = 0;
                return;
            }
            digging++;
            if (digging <= TURN_TICKS) {
                return;
            }
            Vec3 toward = Vec3.atCenterOf(target.get()).subtract(mob.position());
            float wanted = (float) (Mth.atan2(toward.z, toward.x) * Mth.RAD_TO_DEG) - 90;
            float head = Mth.degreesDifferenceAbs(mob.getYHeadRot(), wanted);
            float body = Mth.degreesDifferenceAbs(mob.yBodyRot, wanted);
            test.assertTrue(head <= FACING_DEGREES && body <= FACING_DEGREES,
                    "拆的时候没朝着那一块：头偏 " + head + "，身子偏 " + body);
            checked = true;
        }
    }
}
