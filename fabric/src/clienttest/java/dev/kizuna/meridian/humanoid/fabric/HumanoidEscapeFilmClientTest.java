package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.Locale;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.screenshot.TestScreenshotOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 脱困实拍：卫道士被围在 L 形围栏里（先绕再拆）、被围在小围栏里（没处绕）、村民挨打、卫道士被铐住、目标躲在屋里（先绕再拆墙进），各从侧面和正面拍一遍。
 * 不冻结时间：脱困按服务端 tick 数错相检查，冻结单步会打乱节拍。截图本身也要走几 tick，所以帧名写的是真实过去的
 * 服务端 tick 数，出片按它算每帧停多久。绕、开拆、拆掉、走出都由服务端 AI 自己发生。
 */
public final class HumanoidEscapeFilmClientTest implements FabricClientGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid_escape_film");
    private static final int WIDTH = 1280;
    private static final int HEIGHT = 720;
    private static final int MAX_TICKS = 600;
    private static final int BOUND_TICKS = 300;
    private static final int TAIL_TICKS = 40;
    private static final int LEAD_TICKS = 10;
    private static final int GAP = 40;
    private static final int FIELD = 12;
    private static final int CLEAR_HEIGHT = 8;
    private static final int PEN_EAST = 6;
    private static final int PEN_NOTCH = 4;
    private static final int PEN_SOUTH = 7;
    private static final int PEN_FOE_DISTANCE = 4;
    private static final double PEN_OUT = 1.6;
    private static final int FOE_DISTANCE = 6;
    private static final int HOUSE_HEIGHT = 3;
    private static final int HUNTER_DISTANCE = 6;
    private static final double STRONG_WATTS = 1.0e9;

    private enum Scene { DETOUR, PRISONER, VILLAGER, BOUND, BREACH }

    private enum Angle {
        SIDE(new Vec3(-2.5, 2.0, 4.5), new Vec3(-1.2, 1.7, 3.2), new Vec3(0, 8.5, 12),
                new Vec3(-7.0, 4.2, -7.0)),
        FRONT(new Vec3(5.5, 2.8, 4.0), new Vec3(2.6, 1.7, 1.4), new Vec3(9.5, 7.5, 4),
                new Vec3(-2.0, 3.2, -8.5));

        /** 相对东墙（近景）；被铐那场再近些，看得见铐；L 形围栏那场要看见整条绕路，相对演员起点；拆墙进屋那场相对屋子正中，从北面拍。 */
        private final Vec3 near;
        private final Vec3 close;
        private final Vec3 wide;
        private final Vec3 house;

        Angle(Vec3 near, Vec3 close, Vec3 wide, Vec3 house) {
            this.near = near;
            this.close = close;
            this.wide = wide;
            this.house = house;
        }
    }

    private record Cast(Mob mob, Mob foe) { }

    @Override
    public void runTest(ClientGameTestContext context) {
        context.getInput().resizeWindow(WIDTH, HEIGHT);
        try (var world = context.worldBuilder().create()) {
            world.getConnection().waitForChunksRender();
            var server = world.getServer();
            server.runCommand("weather clear");
            server.runCommand("time set noon");
            server.runCommand("difficulty normal");
            server.runCommand("gamemode spectator @a");
            hud(context, true);
            try {
                int index = 0;
                for (Scene scene : Scene.values()) {
                    for (Angle angle : Angle.values()) {
                        film(context, world, scene, angle, index++ * GAP);
                    }
                }
            } finally {
                hud(context, false);
            }
        }
    }

    private static void film(ClientGameTestContext context, TestSingleplayerContext world, Scene scene, Angle angle,
                             int originX) {
        var server = world.getServer();
        String name = (scene.name() + "-" + angle.name()).toLowerCase(Locale.ROOT);
        server.runCommand("tp @a " + originX + " 120 0");
        context.waitTicks(GAP);
        BlockPos center = server.computeOnServer(host -> new BlockPos(originX,
                host.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, originX, 0), 0));
        int radius = scene == Scene.VILLAGER ? 1 : 2;
        server.runOnServer(host -> {
            if (scene == Scene.DETOUR) {
                pen(host.overworld(), center);
            } else if (scene == Scene.BREACH) {
                house(host.overworld(), center);
            } else {
                build(host.overworld(), center, radius, scene == Scene.BOUND);
            }
        });
        Vec3 origin = Vec3.atBottomCenterOf(center);
        Vec3 wall = origin.add(radius, 0, 0);
        Vec3 look = switch (scene) {
            case DETOUR -> origin.add(2.5, 0.5, 2);
            case BREACH -> origin.add(-1, 0.8, -1.5);
            case BOUND -> wall.add(-0.8, 1.1, 0);
            default -> wall.add(0, 1, 0);
        };
        Vec3 eye = switch (scene) {
            case DETOUR -> origin.add(angle.wide);
            case BREACH -> origin.add(angle.house);
            case BOUND -> wall.add(angle.close);
            default -> wall.add(angle.near);
        };
        server.runCommand(String.format(Locale.ROOT, "tp @a %.2f %.2f %.2f facing %.2f %.2f %.2f",
                eye.x, eye.y, eye.z, look.x, look.y, look.z));
        context.waitTicks(LEAD_TICKS);
        world.getConnection().waitForChunksRender();
        Cast cast = server.computeOnServer(host -> cast(host.overworld(), scene, name, center));
        long digs = HumanoidEscape.stats().digsStarted();
        long broken = HumanoidEscape.stats().blocksBroken();
        int limit = scene == Scene.BOUND ? BOUND_TICKS : MAX_TICKS;
        long detours = HumanoidEscape.stats().detours();
        int start = server.computeOnServer(host -> host.getTickCount());
        int outAt = -1;
        int now = 0;
        boolean provoked = false;
        while (now < limit && (outAt < 0 || now < outAt + TAIL_TICKS)) {
            if (!provoked && now >= LEAD_TICKS) {
                server.runOnServer(host -> provoke(host.overworld(), scene, cast));
                provoked = true;
            }
            context.waitTick();
            now = server.computeOnServer(host -> host.getTickCount()) - start;
            int shown = now;
            boolean out = server.computeOnServer(host -> {
                LOGGER.info("脱困录像 {} tick={} 位置={} 在拆={} 绕={} 开拆={} 拆掉={} 目标={} 对手={} 挨打者={}", name, shown,
                        cast.mob.position(), HumanoidEscape.digging(cast.mob),
                        HumanoidEscape.stats().detours() - detours,
                        HumanoidEscape.stats().digsStarted() - digs, HumanoidEscape.stats().blocksBroken() - broken,
                        cast.mob.getTarget() != null, HumanoidBrain.opponent(cast.mob).isPresent(),
                        cast.mob.getLastHurtByMob() != null);
                Vec3 delta = cast.mob.position().subtract(Vec3.atBottomCenterOf(center));
                if (scene == Scene.DETOUR) {
                    return delta.x > PEN_OUT && delta.z < PEN_NOTCH;
                }
                double reach = Math.max(Math.abs(delta.x), Math.abs(delta.z));
                // 拆墙进屋那场反过来：走进屋里才算到了。
                return scene == Scene.BREACH ? reach < radius - 0.4 : reach > radius + 0.6;
            });
            if (out && outAt < 0) {
                outAt = now;
            }
            context.takeScreenshot(TestScreenshotOptions.of(String.format(Locale.ROOT, "escape-%s-%04d", name, now))
                    .disableCounterPrefix());
        }
        LOGGER.info("脱困录像 {} 结束：走出 tick={}，绕 {}，开拆 {}，拆掉 {}", name, outAt,
                HumanoidEscape.stats().detours() - detours,
                HumanoidEscape.stats().digsStarted() - digs, HumanoidEscape.stats().blocksBroken() - broken);
        server.runOnServer(host -> {
            cast.mob.discard();
            cast.foe.discard();
        });
    }

    private static void build(ServerLevel level, BlockPos center, int radius, boolean glass) {
        // 石砖地；木板围墙两格高，朝目标（东）一面下石上木；朝镜头（南）一面和顶用看不见的屏障，不挡镜头。
        // 被铐那场朝目标一面用玻璃（一样拆得动），正面看得见铐。
        ground(level, center);
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                set(level, center.offset(x, 2, z), Blocks.BARRIER);
                if (Math.max(Math.abs(x), Math.abs(z)) < radius) {
                    continue;
                }
                Block lower = Blocks.OAK_PLANKS;
                Block upper = Blocks.OAK_PLANKS;
                if (z == radius) {
                    lower = Blocks.BARRIER;
                    upper = Blocks.BARRIER;
                } else if (x == radius) {
                    lower = glass ? Blocks.GLASS : Blocks.STONE;
                    upper = glass ? Blocks.GLASS : Blocks.OAK_PLANKS;
                }
                set(level, center.offset(x, 0, z), lower);
                set(level, center.offset(x, 1, z), upper);
            }
        }
    }

    private static void ground(ServerLevel level, BlockPos center) {
        for (int x = -FIELD; x <= FIELD; x++) {
            for (int z = -FIELD; z <= FIELD; z++) {
                set(level, center.offset(x, -1, z), Blocks.STONE_BRICKS);
                for (int y = 0; y < CLEAR_HEIGHT; y++) {
                    set(level, center.offset(x, y, z), Blocks.AIR);
                }
            }
        }
    }

    private static void pen(ServerLevel level, BlockPos center) {
        // L 形围栏：窄道东墙外就是目标；偏 60 度、6 格的点落在南头的耳房里，走得到，但出不去。南墙用屏障不挡镜头。
        ground(level, center);
        for (int x = -1; x <= PEN_EAST; x++) {
            for (int z = -1; z <= PEN_SOUTH; z++) {
                boolean corridor = x <= 1 && (x != 0 || z == -1);
                // 东南角填一块：从窄道到耳房最远处要在 8 格以内，才算被围住。
                boolean corner = x == PEN_EAST - 1 && z == PEN_SOUTH - 1;
                boolean room = x >= 1 && (z == PEN_NOTCH || x == PEN_EAST || corner);
                if (z == PEN_SOUTH || (z <= PEN_NOTCH || x == -1) && corridor || z >= PEN_NOTCH && room) {
                    boolean clear = z == PEN_SOUTH;
                    set(level, center.offset(x, 0, z), clear ? Blocks.BARRIER : Blocks.STONE);
                    set(level, center.offset(x, 1, z), clear ? Blocks.BARRIER : Blocks.OAK_PLANKS);
                }
            }
        }
    }

    private static void house(ServerLevel level, BlockPos center) {
        // 五格见方的封闭小屋，没有门：石脚木墙三格高，木顶当中一盏海晶灯；每面墙两扇玻璃窗，看得见屋里的人。
        ground(level, center);
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                set(level, center.offset(x, HOUSE_HEIGHT, z), x == 0 && z == 0 ? Blocks.SEA_LANTERN : Blocks.SPRUCE_PLANKS);
                if (Math.max(Math.abs(x), Math.abs(z)) < 2) {
                    continue;
                }
                boolean window = Math.abs(x) == 1 || Math.abs(z) == 1;
                set(level, center.offset(x, 0, z), Blocks.STONE);
                set(level, center.offset(x, 1, z), window ? Blocks.GLASS : Blocks.OAK_PLANKS);
                set(level, center.offset(x, 2, z), Blocks.OAK_PLANKS);
            }
        }
    }

    private static void set(ServerLevel level, BlockPos pos, Block block) {
        level.setBlockAndUpdate(pos, block.defaultBlockState());
    }

    private static Cast cast(ServerLevel level, Scene scene, String name, BlockPos center) {
        EntityType<? extends Mob> type = scene == Scene.VILLAGER ? EntityTypes.VILLAGER : EntityTypes.VINDICATOR;
        EntityType<? extends Mob> other = scene == Scene.VILLAGER ? EntityTypes.VINDICATOR : EntityTypes.VILLAGER;
        Mob mob = spawn(level, type, HumanoidTier.TRUE_QI, name + "-mob", scene == Scene.BREACH ? center.west(HUNTER_DISTANCE) : center);
        // 空手，拆的时候看得清每一下挥手，也不吃工具加成。
        mob.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        Mob foe = spawn(level, other, HumanoidTier.MORTAL, name + "-foe", switch (scene) {
            case DETOUR -> center.east(PEN_FOE_DISTANCE);
            case BREACH -> center;
            default -> center.east(FOE_DISTANCE);
        });
        foe.setNoAi(true);
        if (scene == Scene.DETOUR || scene == Scene.BREACH) {
            // 不带功法，免得它先退开拉距离，绕路的起点就不固定了。
            HumanoidVindicatorWayfarerClientTest.clearRandomTechniques(mob);
        }
        if (scene == Scene.BOUND) {
            cuff(mob);
        }
        return new Cast(mob, foe);
    }

    private static void provoke(ServerLevel level, Scene scene, Cast cast) {
        if (scene == Scene.VILLAGER) {
            cast.mob.hurtServer(level, level.damageSources().mobAttack(cast.foe), 1.0F);
            return;
        }
        cast.mob.setTarget(cast.foe);
    }

    private static <T extends Mob> T spawn(ServerLevel level, EntityType<T> type, HumanoidTier tier, String name,
                                          BlockPos spot) {
        T mob = type.create(level, EntitySpawnReason.COMMAND);
        mob.setUUID(UUID.nameUUIDFromBytes(("escape-film/" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Vec3 position = Vec3.atBottomCenterOf(spot);
        mob.snapTo(position.x, position.y, position.z, -90, 0);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, tier);
        if (!level.addFreshEntity(mob)) {
            throw new AssertionError("演员未入场：" + name);
        }
        HumanoidTechniqueHost.prepare(mob);
        return mob;
    }

    /** 走 Restraint 自己的上铐入口，镜头里看得到铐。Restraint 在本仓下游，编译期引不到，只能按名字取。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void cuff(Mob mob) {
        try {
            String home = "dev.kizuna.meridian.restraint.";
            Class<?> kind = Class.forName(home + "CuffKind");
            Class<?> tier = Class.forName(home + "CuffTier");
            Object strong = tier.getConstructor(String.class, double.class, double.class)
                    .newInstance("reinforced", STRONG_WATTS, STRONG_WATTS);
            Class.forName(home + "Restraints").getMethod("cuff", LivingEntity.class, kind, tier)
                    .invoke(null, mob, Enum.valueOf((Class<? extends Enum>) kind, "HANDS"), strong);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("上铐失败", failure);
        }
        if (!mob.entityTags().contains(HumanoidEscape.RESTRAINED_TAG)) {
            throw new AssertionError("铐上了却没有被捆标签");
        }
    }

    private static void hud(ClientGameTestContext context, boolean hidden) {
        context.runOnClient((Minecraft client) -> {
            if (client.gui.hud.isHidden() != hidden) {
                client.gui.hud.toggle();
            }
        });
    }
}
