package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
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
 * mobGriefing 关掉不拆；行商有目标一样拆（用户 12-10 定）；凡人、被捆住的不拆；全服每 tick 开拆数不超预算。
 */
public final class HumanoidEscapeGameTest {
    private static final String FIELD = "meridian_humanoid_test:open_field";
    private static final BlockPos CELL = new BlockPos(2, 1, 2);
    private static final BlockPos FOE = new BlockPos(6, 1, 2);
    private static final int FLOOR_X = 8;
    private static final int FLOOR_Z = 10;
    private static final int DIG_TICKS = 300;

    @GameTest(structure = FIELD, maxTicks = DIG_TICKS + 40)
    public void walledPillagerDigsOnlyTowardFoe(GameTestHelper test) {
        floor(test);
        cell(test, CELL, Blocks.STONE, Blocks.STONE);
        Mob prisoner = spawn(test, EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, "dig-pillager", CELL);
        Mob foe = foe(test, "dig-foe", FOE);
        prisoner.setTarget(foe);
        long broken = HumanoidEscape.stats().blocksBroken();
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
            test.assertTrue(HumanoidEscape.stats().blocksBroken() - broken <= 2, "拆的块数超过一列两块");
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
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }
}
