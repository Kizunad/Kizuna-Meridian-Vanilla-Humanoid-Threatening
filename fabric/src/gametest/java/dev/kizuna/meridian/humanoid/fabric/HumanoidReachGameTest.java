package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * 对手站在高处、没有路上去：不对空出招，先找路，找不到就退到对手够不着的地方守着，不拆对手脚下那格；
 * 对手一下来接着打；有台阶就上去打；拿弩的照样射。轻身一跃最多三格，两格高的真气档自己上得去，要看退守得站五格高。
 */
public final class HumanoidReachGameTest {
    private static final String FIELD = "meridian_humanoid_test:open_field";
    private static final int WIDTH = 7;
    private static final int LENGTH = 24;
    private static final BlockPos TOP = new BlockPos(4, 3, 14);
    private static final BlockPos PEAK = new BlockPos(4, 6, 14);
    private static final BlockPos START = new BlockPos(4, 1, 6);
    private static final int WATCHED = 400;
    private static final int LIMIT = 1200;

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void foeOnALedgeIsWaitedOutThenFought(GameTestHelper test) {
        floor(test);
        for (int y = 1; y < PEAK.getY(); y++) {
            test.setBlock(PEAK.atY(y), Blocks.OBSIDIAN);
        }
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, "ledge", START);
        hunter.setTarget(quarry(test, "ledge-foe", PEAK));
        Mob foe = (Mob) hunter.getTarget();
        int[] casts = new int[1];
        test.onEachTick(() -> {
            // 头几秒在找路、运气备战；退开以后就不该再有出招。
            if (HumanoidReach.evaded(hunter, foe) > 2 * HumanoidReach.PATIENCE && HumanoidTechniqueHost.hasActiveCast(hunter)) {
                casts[0]++;
            }
        });
        test.runAfterDelay(WATCHED, () -> {
            test.assertTrue(casts[0] == 0, "够不着还出招，出了 " + casts[0] + " 刻");
            waitsClear(test, hunter, foe);
            test.assertTrue(HumanoidReach.evaded(hunter, foe) >= HumanoidReach.EVADED_TICKS,
                    "躲了这么久没数够 " + HumanoidReach.evaded(hunter, foe));
            float before = foe.getHealth();
            standAt(test, foe, new BlockPos(4, 1, 19));
            test.succeedWhen(() -> {
                test.assertTrue(foe.getHealth() < before || !foe.isAlive(), "对手下来了，他没接着打 " + state(hunter, foe));
                System.out.println("HUMANOID_TEST_OK foe_on_a_ledge_is_waited_out_then_fought");
            });
        });
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void blockUnderTheFoeIsLeftAlone(GameTestHelper test) {
        // 一格见方、两格高的石柱，拆得动；拆了他就钻到对手脚底下去了。
        Mob hunter = scene(test, "pillar", Blocks.STONE, 0);
        Mob foe = (Mob) hunter.getTarget();
        // 他可能正跃上去又落下来，那一刻会从头数：过了这段时间，等到他退开守着为止。
        test.startSequence().thenIdle(WATCHED).thenWaitUntil(() -> {
            test.assertTrue(test.getBlockState(TOP.below()).is(Blocks.STONE)
                    && test.getBlockState(TOP.below(2)).is(Blocks.STONE), "拆了对手脚下的柱子");
            // 有轻身的会跃上去打，跃不上去的退开守着；就是不许站在底下。
            if (HumanoidReach.apart(hunter, foe)) {
                waitsClear(test, hunter, foe);
            }
            System.out.println("HUMANOID_TEST_OK block_under_the_foe_is_left_alone");
        }).thenSucceed();
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void aStepUpIsTaken(GameTestHelper test) {
        // 台子背面有一级垫脚的：绕过去上来打。
        Mob hunter = scene(test, "step", Blocks.OBSIDIAN, 1);
        Mob foe = (Mob) hunter.getTarget();
        test.setBlock(new BlockPos(4, 1, 16), Blocks.OBSIDIAN);
        float before = foe.getHealth();
        test.succeedWhen(() -> {
            test.assertTrue(foe.getHealth() < before || !foe.isAlive(), "有路上去却没打着 " + state(hunter, foe));
            System.out.println("HUMANOID_TEST_OK a_step_up_is_taken");
        });
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void crossbowStillShootsUp(GameTestHelper test) {
        floor(test);
        ledge(test, Blocks.OBSIDIAN, 1);
        Mob hunter = spawn(test, EntityTypes.PILLAGER, "crossbow", START);
        hunter.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND,
                new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.CROSSBOW));
        Mob foe = quarry(test, "crossbow-foe", TOP);
        hunter.setTarget(foe);
        float before = foe.getHealth();
        test.succeedWhen(() -> {
            test.assertTrue(foe.getHealth() < before || !foe.isAlive(), "拿弩的没射着 " + state(hunter, foe));
            test.assertFalse(HumanoidReach.holding(hunter), "拿弩的也退开干守着");
            System.out.println("HUMANOID_TEST_OK crossbow_still_shoots_up");
        });
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void foeOnTheFlatIsNeverCountedAsHiding(GameTestHelper test) {
        floor(test);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, "flat", START);
        Mob foe = quarry(test, "flat-foe", new BlockPos(4, 1, 17));
        hunter.setTarget(foe);
        int[] most = new int[1];
        test.onEachTick(() -> {
            if (foe.isAlive()) {
                most[0] = Math.max(most[0], HumanoidReach.evaded(hunter, foe));
            }
        });
        test.runAfterDelay(WATCHED, () -> {
            test.assertTrue(most[0] < HumanoidReach.PATIENCE, "平地上也数成躲着 " + most[0]);
            System.out.println("HUMANOID_TEST_OK foe_on_the_flat_is_never_counted_as_hiding");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void foeAStepAwayIsNeverCountedAsHiding(GameTestHelper test) {
        // 差半步够不着、脚下那格又走不进去（站在栅栏角上那一类）：人就在跟前，不算躲。
        floor(test);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, "near", START);
        Mob foe = quarry(test, "near-foe", START.south(2));
        hunter.setNoAi(true);
        hunter.setTarget(foe);
        // 对手身边一圈矮栅栏：看得见，走不到。
        for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            test.setBlock(START.south(2).relative(side), Blocks.OAK_FENCE);
        }
        int[] most = new int[1];
        test.onEachTick(() -> most[0] = Math.max(most[0], HumanoidReach.evaded(hunter, foe)));
        test.runAfterDelay(2 * HumanoidReach.PATIENCE, () -> {
            test.assertTrue(most[0] == 0, "人就在跟前，也数成躲着 " + most[0]);
            System.out.println("HUMANOID_TEST_OK foe_a_step_away_is_never_counted_as_hiding");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD, maxTicks = LIMIT)
    public void foePacedAroundIsNeverCountedAsHiding(GameTestHelper test) {
        // 绕着步子打的人一会儿贴近、一会儿退到四格外：退开的那几刻也不算对手在躲。
        floor(test);
        BlockPos spot = START.south(4);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, "paced", START);
        Mob foe = quarry(test, "paced-foe", spot);
        hunter.setNoAi(true);
        hunter.setTarget(foe);
        for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            test.setBlock(spot.relative(side), Blocks.OAK_FENCE);
        }
        int[] seen = new int[2];
        test.onEachTick(() -> {
            standAt(test, hunter, seen[1]++ / 10 % 2 == 0 ? START : START.south(2));
            hunter.setOnGround(true);
            seen[0] = Math.max(seen[0], HumanoidReach.evaded(hunter, foe));
        });
        test.runAfterDelay(2 * HumanoidReach.PATIENCE, () -> {
            test.assertTrue(hunter.getNavigation().createPath(foe, 0) != null, "前提不成立：导航没寻路");
            test.assertTrue(seen[0] == 0, "绕着步子打，也数成躲着 " + seen[0]);
            System.out.println("HUMANOID_TEST_OK foe_paced_around_is_never_counted_as_hiding");
            test.succeed();
        });
    }

    private static void waitsClear(GameTestHelper test, Mob hunter, Mob foe) {
        test.assertTrue(HumanoidReach.holding(hunter)
                && HumanoidMotion.distance(hunter, foe) > HumanoidReach.grasp(foe),
                "没退到对手够不着的地方守着 " + state(hunter, foe));
    }

    private static String state(Mob hunter, Mob foe) {
        return "他在 " + hunter.position() + "，对手在 " + foe.position() + "，守着 " + HumanoidReach.holding(hunter)
                + "，数到 " + HumanoidReach.evaded(hunter, foe) + "，姿态 " + HumanoidBrain.stance(hunter.getUUID())
                + "，指令 " + HumanoidBrain.directive(hunter.getUUID()) + "，目标 " + hunter.getTarget() + "，最近 "
                + HumanoidBrain.decisions(hunter.getUUID()).stream().reduce((first, last) -> last)
                        .map(logged -> logged.decision().reason()).orElse("没决策");
    }

    private static Mob scene(GameTestHelper test, String name, Block block, int radius) {
        floor(test);
        ledge(test, block, radius);
        Mob hunter = spawn(test, EntityTypes.VINDICATOR, name, START);
        hunter.setTarget(quarry(test, name + "-foe", TOP));
        return hunter;
    }

    private static void ledge(GameTestHelper test, Block block, int radius) {
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                test.setBlock(TOP.offset(x, -1, z), block);
                test.setBlock(TOP.offset(x, -2, z), block);
            }
        }
    }

    private static void floor(GameTestHelper test) {
        // 四周围起来：冲过头掉下去，看到的就不是这里要看的了。
        for (int x = 0; x <= WIDTH; x++) {
            for (int z = 0; z <= LENGTH; z++) {
                test.setBlock(new BlockPos(x, 0, z), Blocks.OBSIDIAN);
                if (x == 0 || z == 0 || x == WIDTH || z == LENGTH) {
                    for (int y = 1; y <= 4; y++) {
                        test.setBlock(new BlockPos(x, y, z), Blocks.BARRIER);
                    }
                }
            }
        }
    }

    private static Mob quarry(GameTestHelper test, String name, BlockPos spot) {
        Mob quarry = spawn(test, EntityTypes.VILLAGER, name, spot);
        quarry.setNoAi(true);
        return quarry;
    }

    private static void standAt(GameTestHelper test, Mob mob, BlockPos spot) {
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(spot));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
    }

    private static Mob spawn(GameTestHelper test, EntityType<? extends Mob> type, String name, BlockPos spot) {
        Mob mob = type.create(test.getLevel(), EntitySpawnReason.COMMAND);
        mob.setUUID(UUID.nameUUIDFromBytes(("reach/" + name).getBytes(StandardCharsets.UTF_8)));
        standAt(test, mob, spot);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, type == EntityTypes.VILLAGER ? HumanoidTier.MORTAL : HumanoidTier.TRUE_QI);
        test.assertTrue(test.getLevel().addFreshEntity(mob), "实体没加进世界：" + name);
        mob.setOnGround(true);
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }
}
