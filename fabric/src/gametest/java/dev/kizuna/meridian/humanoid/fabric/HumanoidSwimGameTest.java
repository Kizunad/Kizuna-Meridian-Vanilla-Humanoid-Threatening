package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.UUID;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * 掉进深水：三格深、离岸六格，从池底放起，每一种会浮的类人都要露头、上岸、不溺水。村民身体的另外三种情形单列：
 * 有对手（类人大脑接手，原版浮水任务不跑）、挨打在逃、关着 AI 站着。浅水里站着打架的不许被拉走。
 */
public final class HumanoidSwimGameTest {
    private static final String FIELD = "meridian_humanoid_test:retreat";
    private static final int TICKS = 1200;
    private static final int SURFACE_TICKS = 100;
    /** 对手在岸上时先上岸再打，多久得上来。 */
    private static final int THREATENED_TICKS = 300;
    private static final int SIDE = 21;
    private static final int BANK = 4;
    private static final int DEEP = 3;
    private static final int CENTER = SIDE / 2;
    private static final BlockPos BOTTOM = new BlockPos(CENTER, 1, CENTER);
    private static final BlockPos SHORE = new BlockPos(2, DEEP + 1, CENTER);
    private static final String FLEE = "meridian_humanoid_test.swim_flee";

    static {
        HumanoidReactions.define(FLEE, new HumanoidReactions.Profile(HumanoidReactions.Kind.FLEE, null, 0, 0, false));
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void villagerSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.VILLAGER, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void traderSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.WANDERING_TRADER, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void pillagerSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.PILLAGER, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void vindicatorSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.VINDICATOR, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void evokerSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.EVOKER, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void witchSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.WITCH, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void illusionerSwimsAshore(GameTestHelper test) {
        swims(test, EntityTypes.ILLUSIONER, mob -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void hunterSwimsAshore(GameTestHelper test) {
        // 追人：对手站在岸上。
        swims(test, EntityTypes.VINDICATOR, mob -> mob.setTarget(foe(test, EntityTypes.VILLAGER)));
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void threatenedVillagerSwimsAshore(GameTestHelper test) {
        // 大脑接手村民：原版浮水任务不跑，这是沉底的那一种。
        pool(test, DEEP);
        Mob mob = spawn(test, EntityTypes.VILLAGER, BOTTOM);
        var foe = foe(test, EntityTypes.VINDICATOR);
        mob.hurtServer(test.getLevel(), test.getLevel().damageSources().mobAttack(foe), 1);
        boolean[] directed = new boolean[1];
        test.onEachTick(() -> directed[0] |= HumanoidBrain.directing(mob));
        int born = mob.tickCount;
        watch(test, mob, () -> {
            test.assertTrue(directed[0], "大脑一直没接手，等于没测");
            test.assertTrue(mob.tickCount - born <= THREATENED_TICKS, "先在水里打、没先上岸：" + (mob.tickCount - born));
        });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void foeInWaterIsFoughtInPlace(GameTestHelper test) {
        // 对手也在水里、贴着身：出着招的时候不许被拉走。大脑也可能选择拉开距离，自己上了岸也算完。
        pool(test, DEEP);
        Mob mob = spawn(test, EntityTypes.VILLAGER, new BlockPos(BANK + 1, DEEP, CENTER));
        Mob foe = foe(test, EntityTypes.VINDICATOR);
        place(test, foe, new BlockPos(BANK, DEEP, CENTER));
        mob.hurtServer(test.getLevel(), test.getLevel().damageSources().mobAttack(foe), 1);
        int[] fought = new int[1];
        boolean[] done = new boolean[1];
        test.onEachTick(() -> {
            if (done[0]) {
                return;
            }
            test.assertTrue(mob.isAlive() && mob.getAirSupply() > 0, "在水里打着淹着了");
            boolean close = mob.isInWater() && foe.isInWater() && mob.distanceTo(foe) < 2.5;
            if (close && HumanoidTechniqueHost.hasActiveCast(mob)) {
                fought[0]++;
                test.assertFalse(HumanoidSwim.steering(mob), "对手就在水里，出着招还被拉去上岸");
            }
            boolean ashore = mob.tickCount > 20 && mob.onGround() && !mob.isInWater();
            if (fought[0] >= 40 || ashore) {
                done[0] = true;
                System.out.println("HUMANOID_TEST_OK fights_in_water " + fought[0] + " ashore=" + ashore);
                test.succeed();
            }
        });
    }

    @GameTest(structure = FIELD, maxTicks = 80)
    public void villagerSwingDoesNotCountForever(GameTestHelper test) {
        // 村民身体不推进挥手的计时：挥过一次以后标记一直在，不能当他一直在打。
        pool(test, 1);
        Mob mob = spawn(test, EntityTypes.VILLAGER, SHORE);
        mob.swing(InteractionHand.MAIN_HAND);
        test.runAfterDelay(40, () -> {
            test.assertFalse(HumanoidSwim.swinging(mob), "挥过一次手，四十刻以后还算在打");
            test.succeed();
        });
    }

    @GameTest(structure = FIELD, maxTicks = 600)
    public void bodyAtTheBankIsSwumAround(GameTestHelper test) {
        // 岸边一排人泡在水里不动，正前方那条路堵死：得往旁边绕着上来。
        pool(test, DEEP);
        for (int side = -1; side <= 1; side++) {
            Mob body = foe(test, EntityTypes.VILLAGER);
            place(test, body, new BlockPos(BANK, DEEP, CENTER + side));
        }
        Mob mob = spawn(test, EntityTypes.VINDICATOR, new BlockPos(BANK + 1, DEEP, CENTER));
        watch(test, mob, () -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void fleeingVisitorSwimsAshore(GameTestHelper test) {
        pool(test, DEEP);
        Mob guest = guest(test);
        HumanoidReactions.assign(guest, FLEE, null, null);
        guest.setNoAi(false);
        HumanoidReactions.provoke(guest, foe(test, EntityTypes.VINDICATOR));
        watch(test, guest, () -> { });
    }

    @GameTest(structure = FIELD, maxTicks = TICKS)
    public void haltedVisitorSwimsAshoreAndStandsAgain(GameTestHelper test) {
        pool(test, DEEP);
        Mob guest = guest(test);
        HumanoidVisitors.halt(guest);
        watch(test, guest, () -> {
            test.assertTrue(guest.isNoAi(), "叫停站着的人游上岸以后没重新站住");
            test.assertFalse(guest.entityTags().contains(HumanoidSwim.ROUSED_TAG), "上了岸还留着放开的记号");
        });
    }

    @GameTest(structure = FIELD, maxTicks = 120)
    public void shallowWaterIsLeftAlone(GameTestHelper test) {
        pool(test, 1);
        Mob mob = spawn(test, EntityTypes.VINDICATOR, BOTTOM);
        int[] wet = new int[1];
        test.onEachTick(() -> {
            wet[0] += mob.isInWater() ? 1 : 0;
            test.assertFalse(HumanoidSwim.steering(mob), "一格深的浅水也被拉着上岸");
        });
        test.runAfterDelay(80, () -> {
            test.assertTrue(wet[0] > 40, "没在浅水里站够，等于没测：" + wet[0]);
            test.succeed();
        });
    }

    private static <T extends Mob> void swims(GameTestHelper test, EntityType<T> type, Consumer<Mob> then) {
        pool(test, DEEP);
        Mob mob = spawn(test, type, BOTTOM);
        then.accept(mob);
        watch(test, mob, () -> { });
    }

    private static void watch(GameTestHelper test, Mob mob, Runnable ashore) {
        // 露头的时限短过憋气的时限；从露头到上岸，气不许耗光。
        int[] state = new int[2];
        boolean[] up = new boolean[1];
        double land = test.absolutePos(SHORE).getY();
        test.onEachTick(() -> {
            if (state[1] != 0) {
                return;
            }
            state[0]++;
            up[0] |= state[0] > 1 && !mob.isEyeInFluid(FluidTags.WATER);
            test.assertTrue(mob.isAlive(), "淹死了");
            test.assertTrue(mob.getAirSupply() > 0, "气憋光了，位置：" + test.relativeVec(mob.position()));
            if (state[0] == SURFACE_TICKS) {
                test.assertTrue(up[0], "没浮上来，位置：" + test.relativeVec(mob.position()));
            }
            if (mob.onGround() && !mob.isInWater() && mob.getY() >= land - 0.1) {
                state[1] = state[0];
                // 隔一刻再看，叫停是上岸后那一刻做的。
                test.runAfterDelay(3, () -> {
                    ashore.run();
                    System.out.println("HUMANOID_TEST_OK swims_ashore " + mob.getType() + " " + state[1]);
                    test.succeed();
                });
            }
        });
    }

    private static Mob guest(GameTestHelper test) {
        Mob guest = HumanoidVisitors.arrive(test.getLevel(), test.absolutePos(SHORE.east()), UUID.randomUUID(),
                Component.literal("落水的来客")).orElseThrow();
        place(test, guest, BOTTOM);
        return guest;
    }

    private static Mob foe(GameTestHelper test, EntityType<? extends Mob> type) {
        // 站在岸上不动、打不死。
        Mob foe = spawn(test, type, SHORE);
        foe.setNoAi(true);
        foe.setInvulnerable(true);
        return foe;
    }

    private static <T extends Mob> T spawn(GameTestHelper test, EntityType<T> type, BlockPos at) {
        T mob = type.create(test.getLevel(), EntitySpawnReason.COMMAND);
        place(test, mob, at);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, HumanoidTier.TRUE_QI);
        test.assertTrue(test.getLevel().addFreshEntity(mob), "实体没加进世界");
        return mob;
    }

    private static void place(GameTestHelper test, Mob mob, BlockPos at) {
        Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(at));
        mob.snapTo(position.x, position.y, position.z, 0, 0);
    }

    private static void pool(GameTestHelper test, int depth) {
        // 底一层石头，四周岸宽四格、与水面齐平，外圈一道墙。水深不足三格时底垫高。
        for (int x = 0; x < SIDE; x++) {
            for (int z = 0; z < SIDE; z++) {
                boolean rim = x == 0 || z == 0 || x == SIDE - 1 || z == SIDE - 1;
                boolean wet = Math.min(Math.min(x, z), Math.min(SIDE - 1 - x, SIDE - 1 - z)) >= BANK;
                for (int y = 0; y <= DEEP + 3; y++) {
                    Block block = Blocks.AIR;
                    if (y <= DEEP) {
                        block = wet && y > 0 && y <= depth ? Blocks.WATER : Blocks.STONE;
                        if (wet && y > depth) {
                            block = Blocks.AIR;
                        }
                    } else if (rim) {
                        block = Blocks.STONE;
                    }
                    test.setBlock(new BlockPos(x, y, z), block);
                }
            }
        }
    }
}
