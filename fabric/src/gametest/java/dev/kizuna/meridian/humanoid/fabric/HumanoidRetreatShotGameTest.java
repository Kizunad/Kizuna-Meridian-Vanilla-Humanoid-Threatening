package dev.kizuna.meridian.humanoid.fabric;

import com.mojang.authlib.GameProfile;
import dev.kizuna.meridian.humanoid.server.HumanoidAssessment;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.testing.RecordingConnection;
import dev.kizuna.meridian.technique.fabric.testing.TestPlayers;
import dev.kizuna.meridian.technique.server.TechniqueState;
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
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrowableItemProjectile;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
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
    private static final int BEARINGS = 8;
    private static final int TRIES = 5;
    private static final int ALLEY_LENGTH = 18;
    private static final int WALL_HEIGHT = 3;
    /** 正侧方的点算在自己这一侧，留一点浮点误差。 */
    private static final double SIDE_SLACK = 1e-3;
    /** 贴脸开场：在投掷最近距离以内，又在女巫往脚下泼魅惑药的两格以外；泼了魅惑双方就停手，测不到退开。 */
    private static final double CLOSE_START = 2.5;
    /** 掷的时候站着不动，只容下浮点和余速；放宽了会把停在线内照投的也放过去。 */
    private static final double THROW_SLACK = 0.05;
    /** 破门卷的打击式：玩家会它、它又不在冷却，战力就压过生物，生物才会撤退。 */
    private static final String READY_STRIKE = "meridian_door_breaker:knock";
    /** 行商的腿法卷：女巫抽到它就会防守腿法。 */
    private static final String PEDDLER_ROAD = "meridian_peddler:road";
    private static final String PEDDLER_PREFIX = "meridian_peddler:";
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

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_shot_witch")
    public void kickTrainedWitchThrowsInsteadOfKickingWhileRetreating(GameTestHelper test) {
        // 生来学了行商腿法的女巫：空地上玩家钉着不动，既没堵她也没追她，撤退时不迎上去出腿，照样边退边掷。
        // 12-21 的红单就是这一卷：一式踢完接下一式，踢的时候手占着，二百多 tick 一瓶没掷。
        watch(test, EntityTypes.WITCH, HumanoidTier.WANDERING_QI, START_DISTANCE, PEDDLER_ROAD);
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_shot_witch_far")
    public void witchBeyondReachComesBackAndThrows(GameTestHelper test) {
        // 退过了头：离玩家 18 格，超出女巫 16 格的跟踪距离，要走回来接着投，不站在够不着的地方干看。
        watch(test, EntityTypes.WITCH, HumanoidTier.WANDERING_QI, BEYOND_REACH);
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_melee")
    public void retreatingVindicatorNeverPassesThroughThePlayer(GameTestHelper test) {
        // 近战怪同样只往自己这一侧退，不从玩家身上穿过去。
        watch(test, EntityTypes.VINDICATOR, HumanoidTier.MORTAL, START_DISTANCE);
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:retreat_points")
    public void retreatPointsAvoidTheThreat(GameTestHelper test) {
        // 空地上从八个方向各试几次，退路都在自己这一侧；死胡同里只剩对手那头时，算没有退路。
        var level = test.getLevel();
        Mob threat = standing(test, CENTRE, false);
        Mob mob = standing(test, CENTRE.east(2), false);
        for (int bearing = 0; bearing < BEARINGS * TRIES; bearing++) {
            double angle = Math.TAU * bearing / BEARINGS;
            Vec3 offset = new Vec3(Math.cos(angle), 0, Math.sin(angle)).scale(START_DISTANCE);
            mob.setPos(threat.position().add(offset));
            mob.setOnGround(true);
            var point = HumanoidMotion.retreatPoint(mob, threat, HumanoidMotion.Directive.RELEASED, 0);
            test.assertTrue(point.isPresent(), "空地上没找到退路：第 " + bearing + " 次");
            test.assertTrue(point.get().subtract(mob.position()).dot(offset) >= -SIDE_SLACK,
                    "退路在对手那一侧：第 " + bearing + " 次，" + point.get());
        }
        BlockPos end = test.absolutePos(CENTRE);
        for (int z = -1; z <= ALLEY_LENGTH; z++) {
            for (int y = 0; y < WALL_HEIGHT; y++) {
                level.setBlockAndUpdate(end.offset(-1, y, z), Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(end.offset(1, y, z), Blocks.STONE.defaultBlockState());
            }
        }
        for (int y = 0; y < WALL_HEIGHT; y++) {
            level.setBlockAndUpdate(end.offset(0, y, -1), Blocks.STONE.defaultBlockState());
        }
        mob.setPos(Vec3.atBottomCenterOf(end));
        mob.setOnGround(true);
        threat.setPos(Vec3.atBottomCenterOf(end.south(2)));
        var blocked = HumanoidMotion.retreatPoint(mob, threat, HumanoidMotion.Directive.RELEASED, 0);
        test.assertTrue(blocked.isEmpty(), "死胡同里要从对手身上穿过去：" + blocked);
        test.succeed();
    }

    @GameTest(maxTicks = TIMEOUT, structure = FIELD, environment = "meridian_humanoid_test:witch_engage")
    public void engagedWitchBacksOffBeforeThrowing(GameTestHelper test) {
        // 玩家空手、不会式，女巫判打得过：从贴脸开始也先退到三格外再掷，照样掷得出。
        // 每一瓶都算，魅惑药也算：两格内才往脚下泼魅惑，泼了就说明一开始没退开。出生外卷关掉，免得她先凑近出招。
        var field = new Field(test);
        Mob witch = field.spawn(EntityTypes.WITCH, HumanoidTier.WANDERING_QI, CLOSE_START);
        Set<Integer> seen = new HashSet<>();
        double[] nearest = {Double.MAX_VALUE};
        var closest = new String[] {""};
        test.onEachTick(() -> {
            field.hold();
            for (Projectile shot : shots(test, witch)) {
                if (!seen.add(shot.getId())) {
                    continue;
                }
                double apart = witch.distanceTo(field.player);
                if (apart < nearest[0]) {
                    nearest[0] = apart;
                    closest[0] = "第 " + test.getTick() + " tick 的" + bottle(shot);
                }
            }
        });
        test.runAfterDelay(WATCH_TICKS, () -> {
            field.connection.disconnectFromClient();
            witch.discard();
            double minimum = HumanoidBrain.config().response().tactics().throwRange().minimum();
            test.assertTrue(!seen.isEmpty(), "女巫对敌 " + WATCH_TICKS + " tick，一瓶也没掷");
            test.assertTrue(nearest[0] > minimum - THROW_SLACK, "女巫在 " + nearest[0] + " 格处就掷了：" + closest[0]);
            test.succeed();
        });
    }

    @GameTest
    public void aimingShooterSquaresUpWhileIdleOneWaits(GameTestHelper test) {
        // 客户端的身体朝向由两端共用的控制器自己算：举着弩站定的几 tick 内转正，没举的照旧等原版慢慢转。
        Mob aiming = standing(test, new BlockPos(2, 1, 3), true);
        Mob idle = standing(test, new BlockPos(5, 1, 3), false);
        test.runAfterDelay(SQUARE_UP_TICKS, () -> {
            float aimed = Math.abs(Mth.wrapDegrees(aiming.yBodyRot - aiming.yHeadRot));
            float waited = Math.abs(Mth.wrapDegrees(idle.yBodyRot - idle.yHeadRot));
            test.assertTrue(aimed < 1, "举着弩站定 " + SQUARE_UP_TICKS + " tick，身体还偏着头 " + aimed + " 度");
            test.assertTrue(waited > 45, "没举弩的也被转正了，身体只偏 " + waited + " 度");
            test.succeed();
        });
    }

    private static String bottle(Projectile shot) {
        // 药瓶实体的名字都一样，要看里面装的是什么。
        return shot instanceof ThrowableItemProjectile thrown
                ? thrown.getItem().getHoverName().getString() : shot.getName().getString();
    }

    private static Mob standing(GameTestHelper test, BlockPos at, boolean aiming) {
        // 不带 AI 站着的掠夺者，身体比头偏 90 度。
        Mob mob = test.spawnWithNoFreeWill(EntityTypes.PILLAGER, at);
        mob.setNoAi(true);
        mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
        mob.setAggressive(aiming);
        mob.setYRot(90);
        mob.yBodyRot = 90;
        mob.yHeadRot = 0;
        return mob;
    }

    private static void watch(GameTestHelper test, EntityType<? extends Mob> type, HumanoidTier tier, double distance) {
        watch(test, type, tier, distance, null);
    }

    private static void watch(GameTestHelper test, EntityType<? extends Mob> type, HumanoidTier tier, double distance,
                              String volume) {
        // 玩家持铁剑、一式就绪，站着不动；生物每 tick 只要还在撤退、控制还在大脑手里，这时新出现的箭或药瓶才算数，
        // 免得把还没撤退、或退无可退交还原版时射的当成边退边射。
        var field = new Field(test);
        var player = field.player;
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_SWORD));
        TechniqueFabric.service().learn(player.getUUID(), READY_STRIKE);
        Mob mob = field.spawn(type, tier, distance, volume);
        Set<Integer> seen = new HashSet<>();
        int[] count = new int[2];
        String[] kicked = {null};
        double[] farthest = new double[1];
        double[] turned = new double[1];
        boolean[] splashed = new boolean[1];
        boolean[] before = new boolean[1];
        double[] near = {0, 0};
        test.onEachTick(() -> {
            field.hold();
            boolean retreating = HumanoidBrain.directing(mob)
                    && HumanoidBrain.stance(mob.getUUID()).filter(HumanoidAssessment.Stance.RETREAT::equals).isPresent();
            count[0] += retreating ? 1 : 0;
            // 撤退开始时离人多远，之后最多再靠近多少；远处走回射程里的不算。
            double apart = mob.distanceTo(player);
            near[0] = retreating && !before[0] ? Math.min(apart, NEARBY) : near[0];
            near[1] = retreating ? Math.max(near[1], near[0] - apart) : near[1];
            before[0] = retreating;
            if (volume != null && retreating && kicked[0] == null) {
                kicked[0] = HumanoidTechniqueHost.activeTechnique(mob).filter(id -> id.startsWith(PEDDLER_PREFIX))
                        .map(id -> "第 " + test.getTick() + " tick 起手 " + id + "，离玩家 " + String.format("%.2f", apart) + " 格")
                        .orElse(null);
            }
            for (Projectile shot : shots(test, mob)) {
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
            field.connection.disconnectFromClient();
            boolean learned = volume == null || knows(mob, volume);
            mob.discard();
            test.assertTrue(count[0] > MINIMUM_RETREAT_TICKS, type + " 没有撤退，这条用例没测到东西：撤退 " + count[0] + " tick");
            if (volume != null) {
                test.assertTrue(learned, type + " 没学到 " + volume + "，这条用例没测到东西");
                test.assertTrue(kicked[0] == null, type + " 没被堵也没被追，撤退时却迎上去出腿：" + kicked[0]);
            }
            test.assertTrue(count[1] > 0 || type == EntityTypes.VINDICATOR, type + " 撤退了 " + count[0] + " tick，一次也没有射出或掷出");
            test.assertTrue(turned[0] < FACING_LIMIT, type + " 出手时身体偏开玩家 " + turned[0] + " 度");
            test.assertTrue(near[1] < CLOSING_LIMIT, type + " 撤退时反而朝玩家靠近了 " + near[1] + " 格");
            if (type == EntityTypes.WITCH) {
                // 退到瓶子泼不到的地方掷等于没还手：掷的时候要在投掷距离内，玩家身上要真沾到药。
                double reach = HumanoidBrain.config().response().tactics().throwRange().maximum();
                test.assertTrue(farthest[0] < reach + 1, "女巫在 " + farthest[0] + " 格外掷瓶，投掷距离是 " + reach);
                test.assertTrue(splashed[0], "女巫掷了 " + count[1] + " 瓶，一瓶也没泼到站着不动的玩家");
            }
            test.succeed();
        });
    }

    private static boolean knows(Mob mob, String volume) {
        // 卷里的式全学会了。
        var state = HumanoidTechniqueHost.prepare(mob).body().currentBody();
        var known = TechniqueState.read(state).getKnownList().stream().map(entry -> entry.getTechnique()).toList();
        return known.containsAll(TechniqueFabric.service().registry().findVolume(volume).orElseThrow().getTechniquesList());
    }

        private static List<Projectile> shots(GameTestHelper test, Mob mob) {
        // 刚离手、还在生物身边的箭和药瓶。
        return test.getLevel().getEntitiesOfClass(Projectile.class, mob.getBoundingBox().inflate(START_DISTANCE),
                shot -> shot.getOwner() == mob);
    }

    /** 场地正中站着不动的玩家，以及冲着玩家来的生物。 */
    private static final class Field {
        private final GameTestHelper test;
        private final Vec3 centre;
        private final ServerPlayer player;
        private final RecordingConnection connection =
                new RecordingConnection(CHANNELS.stream().map(Identifier::parse).toList());

        private Field(GameTestHelper test) {
            // 玩家空手、生存模式。
            this.test = test;
            var level = test.getLevel();
            centre = Vec3.atBottomCenterOf(test.absolutePos(CENTRE));
            player = new ServerPlayer(level.getServer(), level, new GameProfile(UUID.randomUUID(), "retreat_shot"),
                    ClientInformation.createDefault());
            TestPlayers.logIn(player, connection);
            player.setGameMode(GameType.SURVIVAL);
            hold();
        }

        private void hold() {
            // 每 tick 钉在原地、回满血。
            player.snapTo(centre.x, centre.y, centre.z, 0, 0);
            player.setHealth(player.getMaxHealth());
        }

        private Mob spawn(EntityType<? extends Mob> type, HumanoidTier tier, double distance) {
            return spawn(type, tier, distance, null);
        }

        private Mob spawn(EntityType<? extends Mob> type, HumanoidTier tier, double distance, String volume) {
            // 放在玩家正南 distance 格，盯上玩家；给了卷就换掉出生随机抽的外卷，入世界时照这卷学。
            var level = test.getLevel();
            Mob mob = type.create(level, EntitySpawnReason.COMMAND);
            mob.snapTo(centre.x, centre.y, centre.z + distance, 180, 0);
            HumanoidSpeciesBirths.birth(mob, tier);
            if (volume != null) {
                ((HumanoidEntityAccess) mob).meridian$birthVolumes(
                        new BirthVolumes(tier, List.of(volume), BirthVolumes.Equipment.PENDING));
            }
            if (type == EntityTypes.PILLAGER) {
                mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.CROSSBOW));
            }
            if (type == EntityTypes.VINDICATOR) {
                mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_AXE));
            }
            mob.setPersistenceRequired();
            level.addFreshEntity(mob);
            mob.setTarget(player);
            return mob;
        }
    }
}
