package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.BirthOutfit;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.PatrollingMonster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 每种身份挑一个穿了东西的人站到镜头前拍近景：正面、侧后各一张，看盔甲画没画上、和村民袍子、鼻子穿不穿模。
 * 挑人只看身份表按 UUID 抽出的样子，出生仍走正常的身体出生入口。
 */
public final class BirthOutfitClientTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid_outfit_film");
    private static final int WIDTH = 960;
    private static final int HEIGHT = 540;
    private static final int SETTLE_TICKS = 40;
    private static final int POSE_TICKS = 10;
    private static final int CLEAR_HEIGHT = 4;
    private static final int SEARCH = 4096;
    private static final double CENTER = 0.5;
    private static final double CAMERA_DISTANCE = 2.2;
    private static final float FRONT_YAW = 180;
    private static final float BACK_YAW = 35;
    private static final float CAMERA_PITCH = 8;

    private record Sitter(String outfit, EntityType<? extends Mob> type, HumanoidTier tier, String tag,
                          boolean leader) { }

    private static final List<Sitter> SITTERS = List.of(
            new Sitter("villager", EntityTypes.VILLAGER, HumanoidTier.MORTAL, null, false),
            new Sitter("villager_martial", EntityTypes.VILLAGER, HumanoidTier.TRUE_QI, null, false),
            new Sitter("village_guard", EntityTypes.VILLAGER, HumanoidTier.WANDERING_QI,
                    HumanoidDuties.GUARD_VILLAGE_TAG, false),
            new Sitter("officer", EntityTypes.VILLAGER, HumanoidTier.WANDERING_QI,
                    BirthOutfit.TAG_PREFIX + "officer", false),
            new Sitter("traveler", EntityTypes.WANDERING_TRADER, HumanoidTier.MORTAL, null, false),
            new Sitter("bandit", EntityTypes.PILLAGER, HumanoidTier.WANDERING_QI, null, false),
            new Sitter("bandit_heavy", EntityTypes.VINDICATOR, HumanoidTier.TRUE_QI, null, false),
            new Sitter("bandit_captain", EntityTypes.PILLAGER, HumanoidTier.TRUE_QI, null, true),
            new Sitter("sorcerer", EntityTypes.EVOKER, HumanoidTier.TRUE_QI, null, false),
            new Sitter("witch", EntityTypes.WITCH, HumanoidTier.WANDERING_QI, null, false));

    @Override
    public void runTest(ClientGameTestContext context) {
        context.getInput().resizeWindow(WIDTH, HEIGHT);
        try (var world = context.worldBuilder().create()) {
            world.getConnection().waitForChunksRender();
            var server = world.getServer();
            server.runCommand("weather clear");
            server.runCommand("time set noon");
            server.runCommand("gamerule doDaylightCycle false");
            server.runCommand("gamemode spectator @a");
            int floor = server.computeOnServer(host ->
                    host.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 0));
            server.runCommand("fill -4 " + (floor - 1) + " -4 4 " + (floor - 1) + " 4 grass_block");
            server.runCommand("fill -4 " + floor + " -4 4 " + (floor + CLEAR_HEIGHT) + " 4 air");
            context.waitTicks(SETTLE_TICKS);
            context.runOnClient(client -> {
                if (!client.gui.hud.isHidden()) {
                    client.gui.hud.toggle();
                }
            });
            for (var sitter : SITTERS) {
                var mob = sit(world, sitter, floor);
                shoot(context, world, sitter.outfit() + "-front", floor, FRONT_YAW);
                shoot(context, world, sitter.outfit() + "-back", floor, BACK_YAW);
                server.runOnServer(host -> mob.discard());
            }
        }
    }

    private static Mob sit(TestSingleplayerContext world, Sitter sitter, int floor) {
        return world.getServer().computeOnServer(server -> {
            var level = server.overworld();
            var outfit = BirthOutfits.table().find(sitter.outfit()).orElseThrow();
            var mob = sitter.type().create(level, EntitySpawnReason.COMMAND);
            mob.setUUID(dressed(outfit, level.getSeed()));
            mob.snapTo(CENTER, floor, CENTER, 0, 0);
            mob.setYHeadRot(0);
            mob.setYBodyRot(0);
            mob.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0);
            mob.setNoAi(true /* noAi */);
            mob.setPersistenceRequired();
            // 近景要拍出生穿戴，打开测试里默认关着的随机穿戴。
            mob.addTag(BirthOutfit.GAMETEST_OPT_IN);
            if (sitter.tag() != null) {
                mob.addTag(sitter.tag());
            }
            if (sitter.leader() && mob instanceof PatrollingMonster patrolling) {
                patrolling.setPatrolLeader(true /* leader */);
            }
            HumanoidSpeciesBirths.birth(mob, sitter.tier());
            // 手里的兵器挡脸，拍盔甲时收起来。
            mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
            if (!level.addFreshEntity(mob)) {
                throw new AssertionError(sitter.outfit() + " 未入场");
            }
            LOGGER.info("出生穿戴近景 {} 头={} 胸={} 腿={} 脚={}", sitter.outfit(),
                    mob.getItemBySlot(EquipmentSlot.HEAD), mob.getItemBySlot(EquipmentSlot.CHEST),
                    mob.getItemBySlot(EquipmentSlot.LEGS), mob.getItemBySlot(EquipmentSlot.FEET));
            boolean bare = mob.getItemBySlot(EquipmentSlot.CHEST).isEmpty()
                    && mob.getItemBySlot(EquipmentSlot.HEAD).isEmpty()
                    && mob.getItemBySlot(EquipmentSlot.LEGS).isEmpty()
                    && mob.getItemBySlot(EquipmentSlot.FEET).isEmpty();
            if (bare) {
                throw new AssertionError(sitter.outfit() + " 挑出来的人没穿上");
            }
            return mob;
        });
    }

    private static UUID dressed(BirthOutfit outfit, long seed) {
        // 挑第一个按表会穿两件以上的人；没有就挑穿一件的，拍出来能看到这身份最显眼的样子。
        UUID single = null;
        for (int index = 0; index < SEARCH; index++) {
            var id = new UUID(seed, index);
            int pieces = outfit.dress(id).size();
            if (pieces > 1) {
                return id;
            }
            if (pieces == 1 && single == null) {
                single = id;
            }
        }
        if (single == null) {
            throw new AssertionError(outfit.id() + " 在样本里一件都不穿");
        }
        return single;
    }

    private static void shoot(ClientGameTestContext context, TestSingleplayerContext world, String name, int floor,
                              float yaw) {
        double radians = Math.toRadians(yaw);
        // 原版朝向 yaw 看的方向是 (-sin, cos)；站在人身后这个方向的反方向上，正好对着人。
        double x = CENTER + Math.sin(radians) * CAMERA_DISTANCE;
        double z = CENTER - Math.cos(radians) * CAMERA_DISTANCE;
        world.getServer().runCommand(String.format(Locale.ROOT, "tp @a %.3f %d %.3f %.1f %.1f",
                x, floor, z, yaw, CAMERA_PITCH));
        context.waitTicks(POSE_TICKS);
        world.getConnection().waitForChunksRender();
        context.takeScreenshot(TestScreenshotOptions.of("outfit-" + name).disableCounterPrefix());
    }
}
