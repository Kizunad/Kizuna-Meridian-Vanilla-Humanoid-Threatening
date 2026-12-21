package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidBodyGenerator;
import dev.kizuna.meridian.human.server.HumanAgingRules;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidVariant;
import dev.kizuna.meridian.humanoid.server.RegionInventory;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.HealthHostProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import dev.kizuna.meridian.protocol.pb.HealthHostMessages;
import dev.kizuna.meridian.protocol.pb.HealthMessages;
import dev.kizuna.meridian.protocol.pb.MeridianMessages;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.ConversionParams;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static dev.kizuna.meridian.humanoid.fabric.HumanoidGameTestTicks.DEFAULT_TIMEOUT;

/**
 * 类人宿主的真实 Fabric 服务端回归；测试入口只通过公开字节协议访问健康宿主。
 */
public final class HumanoidGameTest {
    private static final double EXCESSIVE_EXERTION_POWER = 1_000_000;
    private static final int SPAWN_X = 2;
    private static final int SPAWN_Y = 2;
    private static final int SPAWN_Z = 2;
    private static final int SECOND_SPAWN_X = 4;
    private static final int UNCLAIMED_SPAWN_Z = 5;
    private static final int OFF_THREAD_TIMEOUT_SECONDS = 5;
    private static final int RECEIPT_COUNT = 32;
    private static final int REMOVED_ENTITY_COUNT = 2;
    private static final int RAID_ENTITY_COUNT = 32;
    private static final int RAID_GRID_WIDTH = 8;
    private static final long CLOCK_ADVANCE_TICKS = 2;
    private static final UUID CLOCK_ENTITY_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");
    /** 绑定时只剩的寿元，按主世界倍率折成现实秒：半秒，比没结清的那一段短，下一次结清一定走到寿尽。 */
    private static final double DYING_REAL_SECONDS = 0.5;
    /** 绑定时身体已有这么久没结清，比 DYING_REAL_SECONDS 长。 */
    private static final long UNSETTLED_MILLIS = 1_000;
    /** 正头顶空中的落点，地面上走不到。 */
    private static final double UNREACHABLE_HEIGHT = 30;
    /** 数寻路次数的窗口；不退避时导航一停就每 5 tick 重寻一次，约 40 次。 */
    private static final int BACKOFF_WINDOW_TICKS = 200;
    /** 失败后按 20、40、80 tick 退避，窗口里应只寻四五次。 */
    private static final int MAX_BACKOFF_PATHS = 8;
    /** 离地追击用例里对手隔开的格数，在默认 8 格场地以内。 */
    private static final int FOLLOW_OPPONENT_BLOCKS = 4;
    private static final UUID RESTORED_CLOCK_ENTITY_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID VANILLA_DAMAGE_ENTITY_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID PLAYER_ATTACK_ENTITY_ID = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private static final long PRECISION_WORLD_SEED = 0;
    private static final List<UUID> PRECISION_ENTITY_IDS = List.of(
            UUID.fromString("91b98b98-31fc-4317-9381-0b98c1828409"),
            UUID.fromString("00000000-0000-0000-0000-000000000001"));
    private static final List<EntityType<? extends LivingEntity>> CLAIMED_TYPES = List.of(
            EntityTypes.VILLAGER,
            EntityTypes.WANDERING_TRADER,
            EntityTypes.PILLAGER,
            EntityTypes.VINDICATOR,
            EntityTypes.EVOKER,
            EntityTypes.WITCH,
            EntityTypes.ILLUSIONER);

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void exertionChargesOnceRejectsCapacityAndChecksBoundIdentity(GameTestHelper context) {
        // 生物做功走普通命令，成功重试不重复消耗，业务拒绝也不留下部分疲劳。
        var entity = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(entity);
        var initial = inspect(entity).getBody();
        var request = exertion(entity, initial, 1);
        var first = exchange(request);
        context.assertTrue(first.hasBody(), "类人宿主未接受做功：" + first);
        var exerted = first.getBody();
        context.assertTrue(exerted.getRevision() == initial.getRevision() + 1, "做功未提交一次");
        context.assertTrue(!first.hasHealth(), "做功不应返回健康效果回执");
        context.assertTrue(!exerted.getTissueStatesList().equals(initial.getTissueStatesList()),
                "做功没有增加疲劳");
        context.assertTrue(exchange(request).getBody().equals(exerted), "重复请求多扣了疲劳");
        var rejected = exchange(exertion(entity, exerted, EXCESSIVE_EXERTION_POWER));
        context.assertTrue(rejected.getFailure().getCode() == MeridianMessages.FailureCode.TISSUE_LOAD_EXCEEDED,
                "能力不足未返回原始失败码");
        context.assertTrue(inspect(entity).getBody().equals(exerted), "被拒请求留下了身体改动");
        var other = exerted.toBuilder().setId("meridian_humanoid:entity/" + UUID.randomUUID()).build();
        var denied = exchange(exertion(entity, other, 1));
        context.assertTrue(denied.getFailure().getCode() == MeridianMessages.FailureCode.ACCESS_DENIED,
                "生物宿主没有检查绑定身体身份");
        context.succeed();
    }

    private static HealthHostMessages.HealthHostRequest exertion(LivingEntity entity,
                                                                 BodyMessages.BodySnapshot body, double power) {
        // 使用实际手臂组织，不允许客户端上报组织、时长或力量。
        String tissueId = body.getStructure().getTissuesList().stream()
                .filter(tissue -> tissue.getTagsList().contains("human:arm_muscle"))
                .findFirst().orElseThrow().getId();
        var load = MeridianMessages.ExertTissue.newBuilder()
                .setTissueId(tissueId)
                .setForceNewtons(1)
                .setPowerWatts(power)
                .setDurationSeconds(1)
                .build();
        var loads = MeridianMessages.ExertTissues.newBuilder().addLoads(load).build();
        var command = MeridianMessages.BodyCommand.newBuilder()
                .setBodyId(body.getId())
                .setExpectedRevision(body.getRevision())
                .setExertTissues(loads)
                .build();
        String requestId = UUID.randomUUID().toString();
        var envelope = MeridianMessages.RequestEnvelope.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(requestId)
                .setBodyCommand(command)
                .build();
        return HealthHostMessages.HealthHostRequest.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(requestId)
                .setSubjectId(entity.getStringUUID())
                .setExertion(envelope)
                .build();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void claimsSevenHumanoidSpeciesAndLeavesOthersUnbound(GameTestHelper context) {
        // 每种生人创建独立身体，其他实体保持 unbound。
        Set<String> bodyIds = new HashSet<>();
        int speciesCount = CLAIMED_TYPES.size();
        for (int index = 0; index < speciesCount; index++) {
            EntityType<? extends LivingEntity> type = CLAIMED_TYPES.get(index);
            LivingEntity entity = context.spawn(type, SPAWN_X + index, SPAWN_Y, SPAWN_Z);
            disableAi(entity);
            HealthHostMessages.HealthHostResponse response = inspect(entity);
            context.assertTrue(response.hasBody(), "生人类型未认领：" + type
                    + " response=" + response + " ready=" + HumanoidFabric.isReady());
            context.assertTrue(bodyIds.add(response.getBody().getId()), "不同生人共享了身体 ID");
            context.assertTrue(((HumanoidEntityAccess) entity).meridian$humanoidBody() != null,
                    "首次查询后未绑定实体身体");
        }

        LivingEntity cow = context.spawn(EntityTypes.COW, SPAWN_X, SPAWN_Y, UNCLAIMED_SPAWN_Z);
        HealthHostMessages.HealthHostResponse unbound = inspect(cow);
        context.assertTrue(unbound.getUnbound(), "非生人实体不应被类人宿主认领");
        context.assertTrue(((HumanoidEntityAccess) cow).meridian$humanoidBody() == null,
                "非生人实体被创建了身体");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void firstQueryCreatesBodyAndHumanUnboundDoesNotCreateOne(GameTestHelper context) throws Exception {
        // 无出生资格的旧实体仍由首次查询建身，缺区域服务时不能留下半创建状态。
        var firstPos = new BlockPos(SPAWN_X, SPAWN_Y, SPAWN_Z);
        LivingEntity fresh = loadedVillager(context, firstPos);
        disableAi(fresh);
        context.assertTrue(((HumanoidEntityAccess) fresh).meridian$humanoidBody() == null,
                "健康查询前不应预先创建身体");
        HealthHostMessages.HealthHostResponse created = inspect(fresh);
        context.assertTrue(created.hasBody(), "首次健康查询未创建身体 response=" + created
                + " ready=" + HumanoidFabric.isReady());

        var secondPos = new BlockPos(SECOND_SPAWN_X, SPAWN_Y, SPAWN_Z);
        LivingEntity blocked = loadedVillager(context, secondPos);
        disableAi(blocked);
        Object delegate = setHumanDelegate(null);
        Villager deferred;
        try {
            deferred = context.spawn(EntityTypes.VILLAGER, secondPos, EntitySpawnReason.NATURAL);
            disableAi(deferred);
            context.assertTrue(((HumanoidEntityAccess) deferred).meridian$awaitingVolumeBirth(),
                    "区域不可用时出生资格被消耗");
            HealthHostMessages.HealthHostResponse response = inspect(blocked);
            context.assertTrue(response.hasFailure()
                            && response.getFailure().getCode() == MeridianMessages.FailureCode.ENVIRONMENT_UNAVAILABLE,
                    "Human 区域服务未绑定时应明确返回环境不可用");
            context.assertTrue(((HumanoidEntityAccess) blocked).meridian$humanoidBody() == null,
                    "Human 区域服务未绑定时不应创建身体");
        } finally {
            restoreHumanDelegate(delegate);
        }
        context.succeedWhen(() -> {
            var access = (HumanoidEntityAccess) deferred;
            context.assertTrue(access.meridian$birthVolumes() != null && !access.meridian$awaitingVolumeBirth(),
                    "区域恢复后没有自动完成出生");
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void existingSnapshotLeavesBodiesAndLoadBoundaryUntouched(GameTestHelper context) {
        // 分别在首查前、已绑定和只暂存原始 NBT 的三个时刻经过公开伤害桥读取。
        var villager = loadedVillager(context, new BlockPos(SPAWN_X, SPAWN_Y, SPAWN_Z));
        var access = (HumanoidEntityAccess) villager;
        context.assertTrue(VanillaDamageFabric.existingMobBody(villager).isEmpty()
                && access.meridian$humanoidBody() == null, "只读查询给无身体村民建了身体");
        var expected = inspect(villager).getBody();
        context.assertTrue(VanillaDamageFabric.existingMobBody(villager).orElseThrow().equals(expected),
                "只读查询改变了已经提交的身体");
        var saved = HumanoidEntityNbt.save(villager);
        access.meridian$humanoidBody(null);
        HumanoidEntityNbt.load(villager, saved);
        long loadedAt = access.meridian$loadedAtMillis();
        var snapshot = VanillaDamageFabric.existingMobBody(villager).orElseThrow();
        context.assertTrue(snapshot.equals(expected) && access.meridian$humanoidBody() == null,
                "读取旧档快照改变了身体或提前恢复了身体");
        context.assertTrue(access.meridian$loadedAtMillis() == loadedAt, "读取旧档快照消耗了载入时间边界");
        System.out.println("PURSE_TEST_OK existing_snapshot_leaves_bodies_and_load_boundary_untouched");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void healthHostRejectsOffThreadAccess(GameTestHelper context) throws Exception {
        // 先在主线程创建，再从线程池查询同一个实体。
        LivingEntity entity = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(entity);
        inspect(entity);
        HealthHostMessages.HealthHostResponse response = CompletableFuture
                .supplyAsync(() -> inspect(entity))
                .get(OFF_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        context.assertTrue(response.hasFailure()
                        && response.getFailure().getCode() == MeridianMessages.FailureCode.ACCESS_DENIED,
                "非主线程健康查询未返回 ACCESS_DENIED");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void nbtRoundTripPreservesSnapshotAndThirtyTwoReceipts(GameTestHelper context) {
        // 保存完整回执窗口，清空实体缓存后验证快照和最后一条请求的幂等重放。
        LivingEntity entity = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(entity);
        ReceiptBatch batch = commitReceipts(context, entity);

        CompoundTag saved = HumanoidEntityNbt.save(entity);
        CompoundTag stored = saved.getCompoundOrEmpty("meridian_humanoid");
        context.assertTrue(stored.getListOrEmpty("receipts").size() == RECEIPT_COUNT,
                "实体 NBT 未保存完整 32 条回执");
        BodyMessages.BodySnapshot beforeRoundTrip = batch.body();
        HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
        access.meridian$humanoidBody(null);
        HumanoidEntityNbt.load(entity, saved);

        HealthHostMessages.HealthHostResponse restored = inspect(entity);
        context.assertTrue(restored.hasBody() && restored.getBody().equals(beforeRoundTrip),
                "实体 NBT 往返改变了权威身体快照");
        HealthHostMessages.HealthHostResponse replay = exchange(batch.requests().get(RECEIPT_COUNT - 1));
        context.assertTrue(replay.hasBody() && replay.hasHealth()
                        && replay.getBody().equals(beforeRoundTrip),
                "恢复后的 32 条回执不能按原 request_id 幂等重放");
        context.succeed();
    }

    private static ReceiptBatch commitReceipts(GameTestHelper context, LivingEntity entity) {
        // 每次命令使用上次提交返回的修订号，填满实体的回执窗口。
        BodyMessages.BodySnapshot currentBody = inspect(entity).getBody();
        String partId = currentBody.getPartStates(0).getId();
        List<HealthHostMessages.HealthHostRequest> requests = new ArrayList<>();
        for (int index = 0; index < RECEIPT_COUNT; index++) {
            HealthHostMessages.HealthHostRequest request = healRequest(entity, currentBody, partId,
                    "gametest:receipt/" + index, 1.0);
            HealthHostMessages.HealthHostResponse response = exchange(request);
            context.assertTrue(response.hasBody() && response.hasHealth(), "健康回执未提交：" + index);
            currentBody = response.getBody();
            requests.add(request);
        }
        return new ReceiptBatch(currentBody, requests);
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void damageAndDeathUseTheSameBodyChain(GameTestHelper context) {
        // 受伤和死亡都应更新首次查询创建的权威身体。
        LivingEntity entity = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(entity);
        BodyMessages.BodySnapshot before = inspect(entity).getBody();
        var damageSources = entity.damageSources();
        entity.hurt(damageSources.generic(), 1.0F);
        HumanoidBodyState afterHit = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
        context.assertTrue(afterHit != null && afterHit.snapshot().getRevision() > before.getRevision(),
                "原版伤害没有进入类人身体事务");

        // 原版死亡回调是可信的外部事实，沿 Damage Addon 的确认路径完成身体死亡清账。
        entity.die(damageSources.genericKill());
        HumanoidBodyState afterDeath = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
        context.assertTrue(afterDeath != null && afterDeath.snapshot().getVitality().getDead(),
                "致死伤害没有标记身体死亡");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void clockAdvancesTwiceOnTheSameBody(GameTestHelper context) {
        // 连续跨服务器 tick 查询，时间计划必须读取同一身体的最新目标。
        LivingEntity entity = spawnBoundClockVillager(context, CLOCK_ENTITY_ID);
        HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
        BodyMessages.BodySnapshot initial = body.snapshot();
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            BodyMessages.BodySnapshot first = inspectAdvancedBody(context, entity, body, initial);
            context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
                inspectAdvancedBody(context, entity, body, first);
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void restoredBodyClockKeepsAdvancingAfterNbtRoundTrip(GameTestHelper context) {
        // 实体 NBT 恢复创建新的事务包装，随后两次推进都须使用新的世界时钟。
        LivingEntity entity = spawnBoundClockVillager(context, RESTORED_CLOCK_ENTITY_ID);
        HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
        HumanoidBodyState original = access.meridian$humanoidBody();
        BodyMessages.BodySnapshot initial = original.snapshot();
        CompoundTag saved = HumanoidEntityNbt.save(entity);
        access.meridian$humanoidBody(null);
        HumanoidEntityNbt.load(entity, saved);
        HealthHostMessages.HealthHostResponse response = inspect(entity);
        context.assertTrue(response.hasBody() && response.getBody().equals(initial),
                "NBT 恢复改变了身体快照：" + response);
        HumanoidBodyState restored = access.meridian$humanoidBody();
        context.assertTrue(restored != null && restored != original, "NBT 恢复没有创建新的身体事务包装");
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            BodyMessages.BodySnapshot first = inspectAdvancedBody(context, entity, restored, initial);
            context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
                inspectAdvancedBody(context, entity, restored, first);
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void villagerTakesVanillaDamageAfterSeveralTicks(GameTestHelper context) {
        // 身体创建后延迟受伤，覆盖 Damage 查询、时间结算和健康事务整条路径。
        LivingEntity entity = spawnBoundClockVillager(context, VANILLA_DAMAGE_ENTITY_ID);
        HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            verifyDelayedDamage(context, entity, body,
                    () -> entity.hurt(entity.damageSources().generic(), 1.0F));
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void villagerTakesPlayerAttackAfterSeveralTicks(GameTestHelper context) {
        // 从原版玩家攻击入口触发伤害，不能仅用健康协议代替一次真实攻击。
        LivingEntity entity = spawnBoundClockVillager(context, PLAYER_ATTACK_ENTITY_ID);
        HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
        var player = context.makeMockPlayer(GameType.SURVIVAL);
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            verifyDelayedDamage(context, entity, body, () -> player.attack(entity));
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void mixedAttributeBodiesKeepHealthDamageAndNbtWorking(GameTestHelper context) {
        // 固定两个已知混属性边界，延迟查询、存档和伤害均走真实宿主。
        List<LivingEntity> entities = PRECISION_ENTITY_IDS.stream()
                .map(id -> spawnMixedVillager(context, id))
                .toList();
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            inspectAndReloadMixedBodies(context, entities);
            context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> verifyMixedDamage(context, entities));
        });
    }

    private static LivingEntity spawnMixedVillager(GameTestHelper context, UUID entityId) {
        // 出生使用五行等量区域和种子 0，变体与库存沿用生产出生方法的同一随机流。
        LivingEntity entity = spawnBoundClockVillager(context, entityId);
        RegionInventory inventory = RegionInventory.fromShares(1, Map.of(
                "meridian:metal", 1.0,
                "meridian:wood", 1.0,
                "meridian:water", 1.0,
                "meridian:fire", 1.0,
                "meridian:earth", 1.0));
        String sourceId = HumanoidFabric.region(entity).sourceId();
        var region = new HumanoidEnvironmentClient.RegionSnapshot(inventory, sourceId);
        var subject = new HumanoidBodyState.BirthSubject(HumanoidSpecies.VILLAGER, entityId, null);
        HumanoidBodyState body = HumanoidBodyState.born(subject, PRECISION_WORLD_SEED, region, HumanoidFabric.now());
        ((HumanoidEntityAccess) entity).meridian$humanoidBody(body);
        return entity;
    }

    private static void inspectAndReloadMixedBodies(GameTestHelper context, List<LivingEntity> entities) {
        // 健康查询先结时；真实实体 NBT 往返必须保留已扣源、在途及当前游标。
        for (LivingEntity entity : entities) {
            HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
            HumanoidBodyState body = access.meridian$humanoidBody();
            BodyMessages.BodySnapshot advanced = inspectAdvancedBody(context, entity, body, body.snapshot());
            CompoundTag saved = HumanoidEntityNbt.save(entity);
            access.meridian$humanoidBody(null);
            HumanoidEntityNbt.load(entity, saved);
            HealthHostMessages.HealthHostResponse restored = inspect(entity);
            context.assertTrue(restored.hasBody() && restored.getBody().equals(advanced),
                    "混属性身体 NBT 恢复失败：" + entity.getUUID() + " response=" + restored);
        }
    }

    private static void verifyMixedDamage(GameTestHelper context, List<LivingEntity> entities) {
        // 两种伤害分别在新的时刻触发结算，不能用前置查询提前消除扩散事件。
        for (LivingEntity entity : entities) {
            HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
            verifyDelayedDamage(context, entity, body,
                    () -> entity.hurt(entity.damageSources().generic(), 1.0F));
        }
        context.runAfterDelay(CLOCK_ADVANCE_TICKS, () -> {
            var player = context.makeMockPlayer(GameType.SURVIVAL);
            for (LivingEntity entity : entities) {
                // 两次命中独立验证结时与扣血，清除首击留下的原版无敌帧。
                entity.invulnerableTime = 0;
                HumanoidBodyState body = ((HumanoidEntityAccess) entity).meridian$humanoidBody();
                verifyDelayedDamage(context, entity, body, () -> player.attack(entity));
            }
            context.succeed();
        });
    }

    private static LivingEntity spawnBoundClockVillager(GameTestHelper context, UUID entityId) {
        // 入世界前固定 UUID，使真实生成器产生可复现的身体；等待时禁用寻路和重力。
        ServerLevel world = context.getLevel();
        Villager entity = EntityTypes.VILLAGER.create(world, EntitySpawnReason.COMMAND);
        context.assertTrue(entity != null, "无法创建测试村民");
        entity.setUUID(entityId);
        BlockPos position = context.absolutePos(new BlockPos(SPAWN_X, SPAWN_Y, SPAWN_Z));
        entity.snapTo(position.getX(), position.getY(), position.getZ(), 0, 0);
        disableAi(entity);
        entity.setNoGravity(true /* noGravity */);
        context.assertTrue(world.addFreshEntity(entity), "测试村民未加入真实世界");
        HealthHostMessages.HealthHostResponse response = inspect(entity);
        context.assertTrue(response.hasBody(), "初始身体未创建：" + response);
        return entity;
    }

    private static BodyMessages.BodySnapshot inspectAdvancedBody(GameTestHelper context, LivingEntity entity,
                                                                 HumanoidBodyState expectedBody,
                                                                 BodyMessages.BodySnapshot previous) {
        // 检查公开响应和已提交游标，失败文案保留实际目标、旧值与协议失败码。
        BodyMessages.TimeCursor expected = HumanoidFabric.now();
        HealthHostMessages.HealthHostResponse response = inspect(entity);
        BodyMessages.BodySnapshot actual = expectedBody.snapshot();
        long expectedMillis = expected.getElapsedMillis();
        BodyMessages.TimeCursor actualTime = actual.getSettledAt();
        long actualMillis = actualTime.getElapsedMillis();
        long previousMillis = previous.getSettledAt().getElapsedMillis();
        context.assertTrue(expectedMillis > previousMillis,
                "服务器时钟没有实际推进");
        context.assertTrue(response.hasBody() && response.getBody().equals(actual)
                        && actualTime.equals(expected) && actual.getRevision() > previous.getRevision(),
                "身体时钟未推进：expected=" + expectedMillis
                        + " actual=" + actualMillis + " previous=" + previousMillis
                        + " response=" + response.getResultCase() + " failure=" + response.getFailure().getCode());
        context.assertTrue(((HumanoidEntityAccess) entity).meridian$humanoidBody() == expectedBody,
                "推进时钟不应替换已绑定的身体实例");
        return actual;
    }

    private static void verifyDelayedDamage(GameTestHelper context, LivingEntity entity,
                                             HumanoidBodyState body, Runnable damage) {
        // 伤害前不查询宿主，让原版伤害调用负责触发延迟结算。
        BodyMessages.BodySnapshot before = body.snapshot();
        BodyMessages.TimeCursor now = HumanoidFabric.now();
        context.assertTrue(now.getElapsedMillis() > before.getSettledAt().getElapsedMillis(),
                "延迟伤害前服务器时钟没有实际推进");
        damage.run();
        BodyMessages.BodySnapshot after = body.snapshot();
        double beforeHp = before.getPartStatesList().stream().mapToDouble(part -> part.getHp()).sum();
        double afterHp = after.getPartStatesList().stream().mapToDouble(part -> part.getHp()).sum();
        context.assertTrue(after.getSettledAt().equals(now) && after.getRevision() > before.getRevision()
                        && afterHp < beforeHp,
                "延迟伤害未推进时钟并扣减身体 HP：before=" + beforeHp + " after=" + afterHp);
        context.assertTrue(((HumanoidEntityAccess) entity).meridian$humanoidBody() == body && entity.isAlive(),
                "非致死伤害不应替换身体或杀死村民");
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void killedAndDiscardedReleasesRetryUntilPersisted(GameTestHelper context) throws Exception {
        // 服务不可用时保留释放记录，恢复后在下一 tick 收到写盘确认才删除。
        int before = pendingCount();
        LivingEntity killed = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        LivingEntity discarded = context.spawn(EntityTypes.VILLAGER, SECOND_SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(killed);
        disableAi(discarded);
        inspect(killed);
        inspect(discarded);
        AuditReproSupport.forgiveRegionDebt(killed);
        AuditReproSupport.forgiveRegionDebt(discarded);
        Object delegate = setHumanDelegate(null);
        try {
            killed.remove(Entity.RemovalReason.KILLED);
            discarded.remove(Entity.RemovalReason.DISCARDED);
            context.assertTrue(pendingCount() == before + REMOVED_ENTITY_COUNT,
                    "KILLED/DISCARDED 没有各写入一条释放账本");

            HumanoidWorldState state = worldState();
            state.retry();
            context.assertTrue(pendingCount() == before + REMOVED_ENTITY_COUNT,
                    "Human 不可用时释放账本不应丢记录");
            List<EnvironmentHostMessages.RegionRelease> pending = pendingEntries();
            List<String> ownReleaseIds = releaseIdsFrom(pending, before);
            EnvironmentHostMessages.RegionRelease first = pending.get(before);
            verifyReleasesAfterRecovery(context, first, ownReleaseIds, delegate);
        } finally {
            restoreHumanDelegate(delegate);
        }
    }

    private static List<String> releaseIdsFrom(List<EnvironmentHostMessages.RegionRelease> pending, int start) {
        // 仅记录当前测试追加的释放请求，下一 tick 按这些 ID 检查删除结果。
        List<String> releaseIds = new ArrayList<>();
        int pendingCount = pending.size();
        for (int index = start; index < pendingCount; index++) {
            releaseIds.add(pending.get(index).getReleaseId());
        }
        return releaseIds;
    }

    private static void verifyReleasesAfterRecovery(GameTestHelper context,
                                                    EnvironmentHostMessages.RegionRelease first,
                                                    List<String> releaseIds, Object delegate) throws Exception {
        // 预提交制造内存 duplicate；tick 末合并保存后，重试才允许删除队列。
        restoreHumanDelegate(delegate);
        context.assertTrue(!HumanoidFabric.release(first), "预提交释放不应同步写盘");
        context.assertTrue(!HumanoidFabric.release(first), "内存 duplicate 不应确认写盘");
        context.runAfterDelay(4 /* recoveryTicks */, () -> {
            context.assertTrue(!containsPending(releaseIds),
                    "已确认持久化的释放应从账本删除，剩余=" + pendingCount());
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void chunkUnloadDoesNotReleaseBody(GameTestHelper context) {
        // 区块卸载只保存实体，不把身体库存释放回环境。
        int before = pendingCount();
        LivingEntity entity = context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(entity);
        inspect(entity);
        entity.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        context.assertTrue(pendingCount() == before,
                "区块卸载不应把实体身体写入释放账本");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void lightningKeepsBoundVillagersAndConvertsUnboundVillager(GameTestHelper context) {
        // 两档身体都保留村民身份；没有身体的村民仍由原版转化为女巫。
        ServerLevel world = context.getLevel();
        world.getServer().setDifficulty(Difficulty.NORMAL, true /* forceDifficulty */);
        List<LightningSurvivor> survivors = new ArrayList<>();
        for (HumanoidVariant variant : HumanoidVariant.values()) {
            survivors.add(strikeBoundVillager(context, variant));
        }
        Villager unbound = strikeUnboundVillager(context);
        context.runAfterDelay(1, () -> {
            for (LightningSurvivor survivor : survivors) {
                verifyLightningSurvivor(context, survivor);
            }
            List<Witch> witches = world.getEntities(EntityTypes.WITCH,
                    unbound.getBoundingBox(), entity -> true);
            context.assertTrue(witches.size() == 1, "无身体村民雷击后没有按原版生成一名女巫");
            context.assertTrue(world.getDifficulty() == Difficulty.NORMAL, "雷击接线改变了世界难度");
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void unloadAndDimensionTransferReleaseSettledLoss(GameTestHelper context) {
        // 卸载区块、跨维度前结清的那一段身体损耗要进释放账本，不能凭空消失。
        // 寿元只留半秒：结清那一段里寿尽，死亡把身上真元全数释放，结清必有释放可查。
        Villager unloaded = (Villager) context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        Villager traveller = (Villager) context.spawn(EntityTypes.VILLAGER, SECOND_SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(unloaded);
        disableAi(traveller);
        // 结清游标要往回拨 UNSETTLED_MILLIS：新测试世界的身体时钟从 0 起走，先等它走过这么远，游标才不成负数。
        whenClockPast(context, UNSETTLED_MILLIS, () -> {
            // 绑定和卸载、传送在同一 tick 里：中间没有别的读取先把身体结清，寿尽只能发生在被测的那次结清里。
            HumanoidBodyState unloadedBody = bindVillagerBody(unloaded, HumanoidVariant.TRUE_QI,
                    HumanoidGameTest::dyingSoon);
            HumanoidBodyState travellerBody = bindVillagerBody(traveller, HumanoidVariant.TRUE_QI,
                    HumanoidGameTest::dyingSoon);
            double unloadedBefore = unloadedBody.releaseInventory().totalQi();
            double unloadedReleased = releasedDuring(() -> unloaded.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK));
            double unloadedLoss = unloadedBefore - unloadedBody.releaseInventory().totalQi();
            context.assertTrue(unloadedLoss > 0, "卸载时身体没有寿尽释放，测不出结清丢失");
            context.assertTrue(unloadedReleased > 0, "卸载时结清的损耗没有进释放账本：损耗 " + unloadedLoss);

            var nether = traveller.level().getServer().getLevel(Level.NETHER);
            var destination = BlockPos.containing(traveller.position());
            nether.getChunkAt(destination);
            var transition = new TeleportTransition(nether,
                    Vec3.atCenterOf(destination), Vec3.ZERO,
                    traveller.getYRot(), traveller.getXRot(), Set.of(),
                    TeleportTransition.PLACE_PORTAL_TICKET);
            double travellerBefore = travellerBody.releaseInventory().totalQi();
            Entity[] arrived = new Entity[1];
            double travellerReleased = releasedDuring(() -> arrived[0] = traveller.teleport(transition));
            double travellerLoss = travellerBefore - travellerBody.releaseInventory().totalQi();
            if (arrived[0] != null) {
                arrived[0].discard();
            }
            context.assertTrue(arrived[0] instanceof Villager, "村民没有实际跨维传送");
            context.assertTrue(travellerLoss > 0, "传送时身体没有寿尽释放，测不出结清丢失");
            context.assertTrue(travellerReleased > 0, "跨维时结清的损耗没有进释放账本：损耗 " + travellerLoss);
            context.succeed();
        });
    }

    private static void whenClockPast(GameTestHelper context, long millis, Runnable action) {
        // 至少隔一个 tick，再按身体时钟的状态等，不数刻。
        context.runAfterDelay(1, () -> {
            if (HumanoidFabric.now().getElapsedMillis() >= millis) {
                action.run();
            } else {
                whenClockPast(context, millis, action);
            }
        });
    }

    private static double releasedDuring(Runnable action) {
        // 同一 tick 内动作前后新入队的释放合计多少元；入队和重试都在主线程，动作期间队列只增不减。
        try {
            int start = pendingCount();
            action.run();
            var pending = pendingEntries();
            double released = 0;
            for (int index = start; index < pending.size(); index++) {
                released += BodyProtobuf.fromInventory(pending.get(index).getReleasedQi()).totalQi();
            }
            return released;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void lightningKeepsVillagerWhoseSavedBodyIsNotBoundYet(GameTestHelper context) {
        // 读档后还没查过身体的村民身上带着存档身体；雷击走和平分支，不能转成女巫把身体丢掉。
        ServerLevel world = context.getLevel();
        world.getServer().setDifficulty(Difficulty.NORMAL, true /* forceDifficulty */);
        Villager original = (Villager) context.spawn(EntityTypes.VILLAGER, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(original);
        inspect(original);
        CompoundTag saved = HumanoidEntityNbt.save(original);
        original.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        Villager restored = AuditReproSupport.restoredVillager(context, saved);
        HumanoidEntityAccess access = (HumanoidEntityAccess) restored;
        context.assertTrue(access.meridian$humanoidBody() == null && access.meridian$humanoidSavedBody().length > 0,
                "读档村民应带着存档身体、还没绑定");
        strikeByLightning(context, restored);
        context.runAfterDelay(1, () -> {
            var witches = world.getEntities(EntityTypes.WITCH, restored.getBoundingBox().inflate(1), entity -> true);
            // 转出来的女巫先清掉再断言，不留到后面的测试里乱跑。
            witches.forEach(Entity::discard);
            context.assertTrue(restored.isAlive() && !restored.isRemoved(), "带存档身体的村民被雷劈后没有留下");
            context.assertTrue(witches.isEmpty(), "带存档身体的村民被雷劈成了女巫");
            context.assertTrue(!access.meridian$humanoidReleaseQueued(), "带存档身体的村民雷击后登记了释放");
            restored.discard();
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void unreachableDestinationBacksOffRepathing(GameTestHelper context) {
        // 走不到的落点：导航停下以后不能每 5 tick 重跑一次寻路，失败一次就隔得更久再试。
        Mob mob = context.spawn(EntityTypes.VINDICATOR, SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(mob);
        var mind = new HumanoidMind();
        var unreachable = mob.position().add(0, UNREACHABLE_HEIGHT, 0);
        var directive = HumanoidMotion.Directive.moveTo(unreachable, HumanoidMotion.Pace.APPROACH);
        int start = mob.tickCount;
        int paths = 0;
        for (int tick = start; tick < start + BACKOFF_WINDOW_TICKS; tick++) {
            mob.tickCount = tick;
            HumanoidMotion.apply(mob, mind, directive, HumanoidGoalAdapter.SPEEDS);
            if (mind.pathedWithin(tick, 1)) {
                paths++;
            }
            // 走到了局部路径的尽头：导航空闲，原来就会触发「空闲重寻」。
            mob.getNavigation().stop();
        }
        mob.discard();
        context.assertTrue(paths <= MAX_BACKOFF_PATHS, "走不到的落点 " + BACKOFF_WINDOW_TICKS + " tick 里寻路 " + paths + " 次");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void airborneFollowRepathsOnLandingWithoutBackoff(GameTestHelper context) {
        // 刚放下、还没落地的 NPC 第一次寻路拿到空路径：那是原版离地不寻路，不是走不到。
        // 不能记成失败退避 20 tick，落地的下一 tick 就要有路追过去（Villager-Fist xbow_guard 偶发站桩即此）。
        Mob mob = context.spawn(EntityTypes.VINDICATOR, SPAWN_X, SPAWN_Y, SPAWN_Z);
        Mob opponent = context.spawn(EntityTypes.VINDICATOR, SPAWN_X, SPAWN_Y, SPAWN_Z + FOLLOW_OPPONENT_BLOCKS);
        disableAi(mob);
        disableAi(opponent);
        var mind = new HumanoidMind();
        mind.engage(opponent);
        int start = mob.tickCount;
        mob.setOnGround(false);
        HumanoidMotion.apply(mob, mind, HumanoidMotion.Directive.FOLLOWING, HumanoidGoalAdapter.SPEEDS);
        boolean airbornePath = mob.getNavigation().getPath() != null;
        int airborneFailures = mind.pathFailures();
        mob.tickCount = start + 1;
        mob.setOnGround(true);
        HumanoidMotion.apply(mob, mind, HumanoidMotion.Directive.FOLLOWING, HumanoidGoalAdapter.SPEEDS);
        var landed = mob.getNavigation().getPath();
        mob.discard();
        opponent.discard();
        context.assertTrue(!airbornePath, "离地时原版导航竟给了路径，用例前提不成立");
        context.assertTrue(airborneFailures == 0, "离地的空路径被记成走不到：" + airborneFailures + " 次");
        context.assertTrue(landed != null && landed.canReach(), "落地下一 tick 没有寻到追对手的路");
        context.succeed();
    }

    private static LightningSurvivor strikeBoundVillager(GameTestHelper context, HumanoidVariant variant) {
        // 显式生成指定档位，雷击后检查着火和真实身体损伤，不能只取消整个雷击方法。
        Villager villager = (Villager) context.spawn(EntityTypes.VILLAGER,
                SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(villager);
        HumanoidBodyState body = bindVillagerBody(villager, variant);
        BodyMessages.BodySnapshot before = body.snapshot();
        villager.setRemainingFireTicks(0);
        strikeByLightning(context, villager);
        BodyMessages.BodySnapshot after = body.snapshot();
        double beforeHp = before.getPartStatesList().stream().mapToDouble(part -> part.getHp()).sum();
        double afterHp = after.getPartStatesList().stream().mapToDouble(part -> part.getHp()).sum();
        context.assertTrue(villager.isOnFire(), "有身体村民雷击后没有执行普通着火逻辑：" + variant);
        context.assertTrue(after.getRevision() > before.getRevision() && afterHp < beforeHp,
                "有身体村民的雷击伤害未经过健康宿主：" + variant);
        return new LightningSurvivor(villager, body, before.getId());
    }

    private static HumanoidBodyState bindVillagerBody(Villager villager, HumanoidVariant variant) {
        return bindVillagerBody(villager, variant, UnaryOperator.identity());
    }

    private static BodyMessages.BodySnapshot dyingSoon(BodyMessages.BodySnapshot body) {
        // 年龄和已耗寿元不动，寿命上限压到主世界再走半秒就到；结清游标往回拨一秒，下一次结清必定跨过寿尽。
        var vitality = body.getVitality();
        double left = HumanAgingRules.configured().agingRate("minecraft:overworld") * DYING_REAL_SECONDS;
        double limit = vitality.getAgeSeconds() + vitality.getSpentLifespanSeconds() + left;
        var settledAt = body.getSettledAt();
        return body.toBuilder()
                .setVitality(vitality.toBuilder().setLifespanLimitSeconds(limit))
                .setSettledAt(settledAt.toBuilder().setElapsedMillis(settledAt.getElapsedMillis() - UNSETTLED_MILLIS))
                .build();
    }

    private static HumanoidBodyState bindVillagerBody(Villager villager, HumanoidVariant variant,
                                                      UnaryOperator<BodyMessages.BodySnapshot> edit) {
        // 用真实生成器和存档恢复入口绑定指定档位，避免随机抽样漏掉某一档。
        var region = HumanoidFabric.region(villager);
        BodyMessages.TimeCursor now = HumanoidFabric.now();
        var entityId = villager.getUUID();
        var request = new HumanoidBodyGenerator.GenerationRequest(
                HumanoidSpecies.VILLAGER, variant, entityId, region.inventory(), now);
        long worldSeed = ((ServerLevel) villager.level()).getSeed();
        BodyMessages.BodySnapshot snapshot = edit.apply(HumanoidFabric.generator().generate(request, worldSeed));
        var saved = new HumanoidBodyState.SavedBody(entityId, snapshot.toByteArray(), new byte[0][], region.sourceId());
        HumanoidBodyState body = HumanoidBodyState.restore(entityId, saved, now, HumanoidSpecies.VILLAGER);
        ((HumanoidEntityAccess) villager).meridian$humanoidBody(body);
        return body;
    }

    private static Villager strikeUnboundVillager(GameTestHelper context) {
        // 读档后尚未建身的村民仍能执行原版女巫转化。
        var position = new BlockPos(SECOND_SPAWN_X, SPAWN_Y, SPAWN_Z);
        Villager villager = loadedVillager(context, position);
        disableAi(villager);
        HumanoidEntityAccess access = (HumanoidEntityAccess) villager;
        context.assertTrue(access.meridian$humanoidBody() == null, "雷击前无身体村民被提前创建了身体");
        strikeByLightning(context, villager);
        context.assertTrue(villager.isRemoved(), "无身体村民雷击后没有按原版移除");
        context.assertTrue(access.meridian$humanoidBody() == null && !access.meridian$humanoidReleaseQueued(),
                "无身体村民雷击时错误创建或释放了身体");
        return villager;
    }

    private static Villager loadedVillager(GameTestHelper context, BlockPos position) {
        // 原版 GameTest 生成器始终以 STRUCTURE 创建实体，只把指定原因传给 finalizeSpawn。
        var level = context.getLevel();
        var villager = EntityTypes.VILLAGER.create(level, EntitySpawnReason.LOAD);
        villager.snapTo(context.absolutePos(position), 0, 0);
        context.assertTrue(level.addFreshEntity(villager), "旧村民没有加入世界");
        return villager;
    }

    private static void strikeByLightning(GameTestHelper context, Villager villager) {
        // 直接触发实体雷击入口，避免闪电实体的范围伤害波及同批测试的其他实体。
        ServerLevel world = context.getLevel();
        LightningBolt lightning = EntityTypes.LIGHTNING_BOLT.create(world, EntitySpawnReason.COMMAND);
        context.assertTrue(lightning != null, "无法创建测试闪电");
        lightning.snapTo(villager.getX(), villager.getY(), villager.getZ(), 0, 0);
        villager.thunderHit(world, lightning);
    }

    private static void verifyLightningSurvivor(GameTestHelper context, LightningSurvivor survivor) {
        // 下一 tick 仍须是同一实体、同一身体，且没有转化女巫或登记移除释放。
        Villager villager = survivor.entity();
        ServerLevel world = context.getLevel();
        context.assertTrue(villager.isAlive() && world.getEntity(villager.getUUID()) == villager,
                "有身体村民雷击后没有保留同一个村民");
        HumanoidEntityAccess access = (HumanoidEntityAccess) villager;
        context.assertTrue(access.meridian$humanoidBody() == survivor.body()
                        && survivor.body().snapshot().getId().equals(survivor.bodyId()),
                "有身体村民雷击后没有保留原身体");
        context.assertTrue(!access.meridian$humanoidReleaseQueued(), "有身体村民雷击后错误释放了身体");
        context.assertTrue(world.getEntities(EntityTypes.WITCH,
                villager.getBoundingBox(), entity -> true).isEmpty(), "有身体村民雷击后错误生成了女巫");
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void zombieVillagerConversionReleasesOriginalBody(GameTestHelper context) {
        // 转为亡灵后不再认领，原有生人身体按死亡路径释放。
        int before = pendingCount();
        Villager villager = (Villager) context.spawn(EntityTypes.VILLAGER,
                SPAWN_X, SPAWN_Y, SPAWN_Z);
        disableAi(villager);
        inspect(villager);
        AuditReproSupport.forgiveRegionDebt(villager);
        // 26.2 的转化参数显式写出：保留装备与拾取能力，与旧版 convertTo(type, true) 相同，转化后无额外初始化。
        Mob converted = villager.convertTo(EntityTypes.ZOMBIE_VILLAGER,
                ConversionParams.single(villager, true /* keepEquipment */, true /* preserveCanPickUpLoot */),
                zombie -> { });
        context.assertTrue(converted != null && converted.getType() == EntityTypes.ZOMBIE_VILLAGER,
                "村民没有转成僵尸村民");
        context.assertTrue(pendingCount() == before + 1,
                "村民转僵尸村民没有按死亡路径写释放账本");
        context.assertTrue(((HumanoidEntityAccess) converted).meridian$humanoidBody() == null,
                "僵尸村民错误迁移了生人身体");
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT)
    public void raidBatchCreatesBodiesForManyClaimedEntities(GameTestHelper context) {
        // 按网格连续生成多种生人，检查批量创建不会共享身体 ID。
        Set<String> ids = new HashSet<>();
        int speciesCount = CLAIMED_TYPES.size();
        for (int index = 0; index < RAID_ENTITY_COUNT; index++) {
            EntityType<? extends LivingEntity> type = CLAIMED_TYPES.get(index % speciesCount);
            LivingEntity raider = context.spawn(type,
                    1 + index % RAID_GRID_WIDTH, SPAWN_Y, 1 + index / RAID_GRID_WIDTH);
            disableAi(raider);
            HealthHostMessages.HealthHostResponse response = inspect(raider);
            context.assertTrue(response.hasBody(), "袭击批量实体未创建身体：" + type);
            context.assertTrue(ids.add(response.getBody().getId()), "袭击批量实体身体 ID 重复");
        }
        context.assertTrue(ids.size() == RAID_ENTITY_COUNT, "袭击压力测试没有处理全部实体");
        context.succeed();
    }

    static HealthHostMessages.HealthHostResponse inspect(LivingEntity entity) {
        // 使用公开字节协议触发只读健康查询。
        String subjectId = entity.getStringUUID();
        return exchange(HealthHostMessages.HealthHostRequest.newBuilder()
                .setProtocolVersion(1)
                .setRequestId("gametest:inspect/" + subjectId)
                .setSubjectId(subjectId)
                .setInspect(true /* inspectBody */)
                .build());
    }

    private static HealthHostMessages.HealthHostResponse exchange(HealthHostMessages.HealthHostRequest request) {
        // 请求和响应都经过协议编解码，覆盖宿主的真实入口。
        return HealthHostProtobuf.decodeResponse(new HumanoidHealthHost().exchange(
                HealthHostProtobuf.encodeRequest(request)));
    }

    private static HealthHostMessages.HealthHostRequest healRequest(LivingEntity entity,
                                                                   BodyMessages.BodySnapshot body,
                                                                   String partId,
                                                                   String requestId,
                                                                   double amount) {
        // 健康目标和剂量独立构造，再装入身体命令与宿主信封。
        BodyMessages.HealthTarget target = BodyMessages.HealthTarget.newBuilder()
                .setPartId(partId)
                .build();
        HealthMessages.Healing dose = HealthMessages.Healing.newBuilder()
                .setTarget(target)
                .setHp(amount)
                .build();
        HealthMessages.HealBody healing = HealthMessages.HealBody.newBuilder()
                .setSourceId("gametest:nbt")
                .addDoses(dose)
                .build();
        MeridianMessages.BodyCommand command = MeridianMessages.BodyCommand.newBuilder()
                .setBodyId(body.getId())
                .setExpectedRevision(body.getRevision())
                .setHealBody(healing)
                .build();
        MeridianMessages.RequestEnvelope effect = MeridianMessages.RequestEnvelope.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(requestId)
                .setBodyCommand(command)
                .build();
        return HealthHostMessages.HealthHostRequest.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(requestId)
                .setSubjectId(entity.getStringUUID())
                .setEffect(effect)
                .build();
    }

    private static void disableAi(LivingEntity entity) {
        // 固定实体位置，避免原版寻路干扰生命周期断言。
        if (entity instanceof Mob mob) {
            mob.setNoAi(true /* aiDisabled */);
        }
    }

    private static HumanoidWorldState worldState() throws Exception {
        // 只在测试中读取世界账本，生产接线不暴露可变队列。
        Field field = HumanoidFabric.class.getDeclaredField("worldState");
        field.setAccessible(true /* allowAccess */);
        Object value = field.get(null);
        if (!(value instanceof HumanoidWorldState state)) {
            throw new IllegalStateException("类人释放账本未初始化");
        }
        return state;
    }

    @SuppressWarnings("unchecked")
    private static List<EnvironmentHostMessages.RegionRelease> pendingEntries() throws Exception {
        // 读取待释放队列，用于确认失败保留和成功删除。
        Field field = HumanoidWorldState.class.getDeclaredField("pending");
        field.setAccessible(true /* allowAccess */);
        return (List<EnvironmentHostMessages.RegionRelease>) field.get(worldState());
    }

    private static int pendingCount() {
        // 将反射读取失败报告为测试失败，不能误判为空队列。
        try {
            return pendingEntries().size();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static boolean containsPending(List<String> releaseIds) {
        // 只检查当前测试创建的记录，避免其他测试队列项干扰。
        try {
            for (EnvironmentHostMessages.RegionRelease release : pendingEntries()) {
                if (releaseIds.contains(release.getReleaseId())) {
                    return true;
                }
            }
            return false;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Object setHumanDelegate(Object value) throws Exception {
        // 临时解除 Human 服务绑定，并清除类人客户端的入口缓存。
        Field delegate = humanDelegateField();
        Object previous = delegate.get(null);
        delegate.set(null, value);
        clearEnvironmentClient();
        return previous;
    }

    private static Object restoreHumanDelegate(Object previous) throws Exception {
        // 恢复原服务后重新发现入口，不沿用临时测试绑定。
        Field delegate = humanDelegateField();
        Object current = delegate.get(null);
        delegate.set(null, previous);
        clearEnvironmentClient();
        return current;
    }

    private static Field humanDelegateField() throws Exception {
        // 从 Fabric 注册的公开入口定位服务绑定。
        List<Object> entrypoints = FabricLoader.getInstance()
                .getEntrypoints("meridian_environment_host", Object.class);
        if (entrypoints.isEmpty()) {
            throw new IllegalStateException("Human 环境入口未加载");
        }
        Field field = entrypoints.get(0).getClass().getDeclaredField("delegate");
        field.setAccessible(true /* allowAccess */);
        return field;
    }

    private static void clearEnvironmentClient() throws Exception {
        // 清除已缓存的入口引用，让后续请求重新绑定服务。
        Field environmentField = HumanoidFabric.class.getDeclaredField("environment");
        environmentField.setAccessible(true /* allowAccess */);
        Object client = environmentField.get(null);
        if (client == null) {
            return;
        }
        Field field = client.getClass().getDeclaredField("endpoint");
        field.setAccessible(true /* allowAccess */);
        field.set(client, null);
    }

    private record ReceiptBatch(BodyMessages.BodySnapshot body,
                                List<HealthHostMessages.HealthHostRequest> requests) {
    }

    private record LightningSurvivor(Villager entity, HumanoidBodyState body, String bodyId) {
    }
}
