package dev.kizuna.meridian.humanoid.fabric;

import com.mojang.authlib.GameProfile;
import dev.kizuna.meridian.humanoid.server.HumanoidAssessment;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.testing.RecordingConnection;
import dev.kizuna.meridian.technique.fabric.testing.TestPlayers;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

/** 边退边射：玩家持兵器、一式就绪，远程怪判打不过要撤退，撤退途中仍要出手；每条单独成批，免得被别的用例的生物和玩家搅进来。 */
public final class HumanoidRetreatShotGameTest {
    private static final String FIELD = "meridian_humanoid_test:retreat";
    private static final BlockPos CENTRE = new BlockPos(20, 0, 20);
    /** 边退边射要看的总时长（tick），orch 12-20 定。 */
    private static final int WATCH_TICKS = 240;
    private static final int TIMEOUT = WATCH_TICKS + 20;
    /** 撤退至少要看到这么多 tick 才算测到了；女巫喝药、施放时会把控制交还原版，占不满全程。 */
    private static final int MINIMUM_RETREAT_TICKS = 60;
    private static final int SQUARE_UP_TICKS = 6;
    /** 出手时身体最多偏开玩家这么多度。 */
    private static final double FACING_LIMIT = 45;
    private static final double NEARBY = 4;
    /** 撤退途中最多比开始撤退时靠近玩家这么多格。 */
    private static final double CLOSING_LIMIT = 1;
    private static final double START_DISTANCE = 3;
    private static final double BEYOND_REACH = 18;
    /** 破门卷的打击式：玩家会它、它又不在冷却，战力就压过生物，生物才会撤退。 */
    private static final String READY_STRIKE = "meridian_door_breaker:knock";
    private static final List<String> CHANNELS = List.of("meridian:body_view", "meridian:gathering_response",
            "meridian:opening_response", "meridian_human:control", "meridian_progression:event",
            "kizuna_players_animation:play", "kizuna_players_animation:stop");

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_shot_pillager")
    public void retreatingPillagerStillShoots(GameTestHelper test) {
        // 固定凡人档：道行高的掠夺者会式，战力不比玩家低，不撤退。
        watch(test, EntityTypes.PILLAGER, HumanoidTier.MORTAL, START_DISTANCE);
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_shot_witch")
    public void retreatingWitchStillThrows(GameTestHelper test) {
        // 固定游炁档：凡人档的女巫完全归原版管，从不撤退。
        watch(test, EntityTypes.WITCH, HumanoidTier.WANDERING_QI, START_DISTANCE);
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_shot_witch_far")
    public void witchBeyondReachComesBackAndThrows(GameTestHelper test) {
        // 退过了头：离玩家 18 格，超出女巫 16 格的跟踪距离，要走回来接着投，不站在够不着的地方干看。
        watch(test, EntityTypes.WITCH, HumanoidTier.WANDERING_QI, BEYOND_REACH);
    }

    @GameTest
    public void aimingShooterSquaresUpWhileIdleOneWaits(GameTestHelper test) {
        // 客户端的身体朝向由两端共用的控制器自己算：举着弩站定的几 tick 内转正，没举的照旧等原版慢慢转。
        Mob aiming = standing(test, 2, true);
        Mob idle = standing(test, 5, false);
        test.runAfterDelay(SQUARE_UP_TICKS, () -> {
            float aimed = Math.abs(Mth.wrapDegrees(aiming.yBodyRot - aiming.yHeadRot));
            float waited = Math.abs(Mth.wrapDegrees(idle.yBodyRot - idle.yHeadRot));
            test.assertTrue(aimed < 1, "举着弩站定 " + SQUARE_UP_TICKS + " tick，身体还偏着头 " + aimed + " 度");
            test.assertTrue(waited > 45, "没举弩的也被转正了，身体只偏 " + waited + " 度");
            test.succeed();
        });
    }

    private static Mob standing(GameTestHelper test, int x, boolean aiming) {
        // 不带 AI 站着的掠夺者，身体比头偏 90 度。
        Mob mob = test.spawnWithNoFreeWill(EntityTypes.PILLAGER, new BlockPos(x, 1, 3));
        mob.setNoAi(true);
        mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
        mob.setAggressive(aiming);
        mob.setYRot(90);
        mob.yBodyRot = 90;
        mob.yHeadRot = 0;
        return mob;
    }

    private static void watch(GameTestHelper test, EntityType<? extends Mob> type, HumanoidTier tier, double distance) {
        // 玩家持铁剑、一式就绪，站着不动；生物每 tick 只要还在撤退、控制还在大脑手里，这时新出现的箭或药瓶才算数，
        // 免得把还没撤退、或退无可退交还原版时射的当成边退边射。
        var level = test.getLevel();
        var player = new ServerPlayer(level.getServer(), level, new GameProfile(UUID.randomUUID(), "retreat_shot"),
                ClientInformation.createDefault());
        var connection = new RecordingConnection(CHANNELS.stream().map(Identifier::parse).toList());
        TestPlayers.logIn(player, connection);
        player.setGameMode(GameType.SURVIVAL);
        Vec3 centre = Vec3.atBottomCenterOf(test.absolutePos(CENTRE));
        player.snapTo(centre.x, centre.y, centre.z, 0, 0);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_SWORD));
        TechniqueFabric.service().learn(player.getUUID(), READY_STRIKE);
        Mob mob = type.create(level, EntitySpawnReason.COMMAND);
        mob.snapTo(centre.x, centre.y, centre.z + distance, 180, 0);
        HumanoidSpeciesBirths.birth(mob, tier);
        if (type == EntityTypes.PILLAGER) {
            mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
        }
        mob.setPersistenceRequired();
        level.addFreshEntity(mob);
        mob.setTarget(player);
        Set<Integer> seen = new HashSet<>();
        int[] count = new int[2];
        double[] farthest = new double[1];
        double[] turned = new double[1];
        boolean[] splashed = new boolean[1];
        boolean[] before = new boolean[1];
        double[] near = {0, 0};
        test.onEachTick(() -> {
            player.snapTo(centre.x, centre.y, centre.z, 0, 0);
            player.setHealth(player.getMaxHealth());
            boolean retreating = HumanoidBrain.directing(mob)
                    && HumanoidBrain.stance(mob.getUUID()).filter(HumanoidAssessment.Stance.RETREAT::equals).isPresent();
            count[0] += retreating ? 1 : 0;
            // 撤退开始时离人多远，之后最多再靠近多少；远处走回射程里的不算。
            double apart = mob.distanceTo(player);
            near[0] = retreating && !before[0] ? Math.min(apart, NEARBY) : near[0];
            near[1] = retreating ? Math.max(near[1], near[0] - apart) : near[1];
            before[0] = retreating;
            for (Projectile shot : level.getEntitiesOfClass(Projectile.class, mob.getBoundingBox().inflate(START_DISTANCE),
                    shot -> shot.getOwner() == mob)) {
                if (seen.add(shot.getId())) {
                    count[1] += retreating ? 1 : 0;
                    farthest[0] = Math.max(farthest[0], retreating ? mob.distanceTo(player) : 0);
                    double toward = Math.toDegrees(Math.atan2(mob.getX() - player.getX(), player.getZ() - mob.getZ()));
                    turned[0] = Math.max(turned[0], retreating ? Math.abs(Mth.wrapDegrees(mob.yBodyRot - toward)) : 0);
                }
            }
            splashed[0] |= !player.getActiveEffects().isEmpty();
        });
        test.runAfterDelay(WATCH_TICKS, () -> {
            connection.disconnectFromClient();
            mob.discard();
            test.assertTrue(count[0] > MINIMUM_RETREAT_TICKS, type + " 没有撤退，这条用例没测到东西：撤退 " + count[0] + " tick");
            test.assertTrue(count[1] > 0, type + " 撤退了 " + count[0] + " tick，一次也没有射出或掷出");
            test.assertTrue(turned[0] < FACING_LIMIT, type + " 出手时身体偏开玩家 " + turned[0] + " 度");
            test.assertTrue(near[1] < CLOSING_LIMIT, type + " 撤退时反而朝玩家靠近了 " + near[1] + " 格");
            if (type == EntityTypes.WITCH) {
                // 退到瓶子泼不到的地方掷等于没还手：掷的时候要在投掷距离内，玩家身上要真沾到药。
                double reach = HumanoidBrain.config().response().tactics().throwDistance();
                test.assertTrue(farthest[0] < reach + 1, "女巫在 " + farthest[0] + " 格外掷瓶，投掷距离是 " + reach);
                test.assertTrue(splashed[0], "女巫掷了 " + count[1] + " 瓶，一瓶也没泼到站着不动的玩家");
            }
            test.succeed();
        });
    }
}
