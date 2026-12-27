package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.protocol.HealthHostProtobuf;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.pb.HealthHostMessages.HealthHostRequest;
import dev.kizuna.meridian.protocol.pb.HealthHostMessages.HealthHostResponse;
import dev.kizuna.meridian.protocol.pb.MeridianMessages;
import dev.kizuna.meridian.protocol.pb.BodyMessages;
import dev.kizuna.meridian.server.BodyHealthHost;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Fabric 健康宿主按物种及其个体判断认领身体。 */
public final class HumanoidHealthHost implements BodyHealthHost {
    static Optional<BodyMessages.BodySnapshot> existingBody(LivingEntity entity) {
        // 直接返回已提交的状态。尚未恢复的旧实体只解码属于自己的原始快照。
        if (!HumanoidFabric.isReady() || !HumanoidFabric.isClaimed(entity)) {
            return Optional.empty();
        }
        var access = (HumanoidEntityAccess) entity;
        if (access.meridian$humanoidLoading() || access.meridian$humanoidLoadFailed()) {
            return Optional.empty();
        }
        var state = access.meridian$humanoidBody();
        if (state != null) {
            return Optional.of(state.snapshot());
        }
        var saved = access.meridian$humanoidSavedBody();
        if (saved == null || saved.length == 0 || !entity.getUUID().equals(access.meridian$humanoidSavedOwner())) {
            return Optional.empty();
        }
        try {
            return Optional.of(HumanoidBodyState.decodeBody(saved));
        } catch (IllegalArgumentException invalid) {
            HumanoidFabric.report(entity, invalid);
            return Optional.empty();
        }
    }

    /** 调试用途，不进正式玩法：调试附属改写类人真元库存的入口；权限检查留在调用方命令层。 */
    public static MeridianMessages.FailureCode debugQi(LivingEntity entity, MeridianMessages.DebugQi request) {
        // 只在服务端主线程进入当前宿主的同一身体事务；未认领或正文未读完按无身体处理。
        Objects.requireNonNull(entity);
        Objects.requireNonNull(request);
        MinecraftServer server = HumanoidFabric.server();
        if (server == null || !server.isSameThread()) {
            return MeridianMessages.FailureCode.ACCESS_DENIED;
        }
        HumanoidSpecies species = HumanoidSpeciesHooks.claimed(entity).orElse(null);
        if (species == null) {
            return MeridianMessages.FailureCode.BODY_NOT_FOUND;
        }
        HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
        if (!HumanoidFabric.isReady() || access.meridian$humanoidLoadFailed()) {
            return MeridianMessages.FailureCode.INTERNAL_ERROR;
        }
        if (access.meridian$humanoidLoading()) {
            return MeridianMessages.FailureCode.BODY_NOT_FOUND;
        }
        BodyMessages.TimeCursor now = HumanoidFabric.now();
        HumanoidBodyState state = bodyState(entity, species, now);
        try {
            // 先推进到当前时钟（同 inspect / 做功入口）；只在有护体时结算的话，生成后走过一段的身体会被拒为待结算。
            HumanoidFabric.enqueueRelease(entity, state.settle(now));
            state.debugQi(request, now);
        } catch (HumanoidBodyState.HumanoidHealthFailure rejected) {
            return rejected.code();
        }
        return MeridianMessages.FailureCode.FAILURE_CODE_UNSPECIFIED;
    }

    @Override
    public Optional<BodyMessages.BodySnapshot> committed(String subjectId) {
        // 已提交的身体：不推进时间、不建身；线程检查和 exchange 开头同一段。
        MinecraftServer server = HumanoidFabric.server();
        if (server == null) {
            return Optional.empty();
        }
        if (!server.isSameThread()) {
            throw new Rejected(MeridianMessages.FailureCode.ACCESS_DENIED);
        }
        LivingEntity entity = findSubject(subjectId);
        if (entity == null) {
            return Optional.empty();
        }
        return existingBody(entity);
    }

    @Override
    public Optional<BodyMessages.BodySnapshot> inspect(String subjectId) {
        // 推进到当前世界时钟再给身体；第一次查询的实体在这里建身。版本没变时给的是同一份消息。
        Subject subject = subject(subjectId);
        if (subject == null) {
            return Optional.empty();
        }
        LivingEntity entity = subject.entity();
        try {
            BodyMessages.TimeCursor now = HumanoidFabric.now();
            HumanoidBodyState state = bodyState(entity, subject.species(), now);
            HumanoidFabric.enqueueRelease(entity, state.settle(now));
            return Optional.of(state.snapshot());
        } catch (HumanoidBodyState.HumanoidHealthFailure rejected) {
            throw new Rejected(rejected.code());
        } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
            throw new Rejected(unavailable.code());
        } catch (Rejected rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            HumanoidFabric.report(entity, failure);
            throw new Rejected(MeridianMessages.FailureCode.INTERNAL_ERROR);
        }
    }

    @Override
    public byte[] exchange(byte[] payload) {
        // 字节入口：解码校验后走同一个对象入口，回包整份校验再编码。
        return HealthHostProtobuf.encodeResponse(handleChecked(HealthHostProtobuf.decodeRequest(payload)));
    }

    @Override
    public HealthHostResponse handle(HealthHostRequest request) {
        // 对象入口：请求照字节入口校验；回去的身体是本宿主账本刚转出的不可变消息，不再整份校验和编码。
        HealthHostProtobuf.checkRequest(request);
        return handleChecked(request);
    }

    private HealthHostResponse handleChecked(HealthHostRequest request) {
        // 线程检查在宿主边界完成，客户端或异步线程不能创建身体；查询直接走 inspect。
        HealthHostResponse.Builder response = HealthHostResponse.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(request.getRequestId());
        Subject subject;
        try {
            if (request.hasInspect()) {
                return inspect(request.getSubjectId())
                        .map(body -> response.setBody(body).build())
                        .orElseGet(() -> unbound(response));
            }
            subject = subject(request.getSubjectId());
        } catch (Rejected rejected) {
            return failure(response, rejected.code());
        }
        if (subject == null) {
            return unbound(response);
        }
        return handleBoundEntity(request, response, subject.entity(), subject.species());
    }

    private record Subject(LivingEntity entity, HumanoidSpecies species) {
    }

    private static Subject subject(String subjectId) {
        // 认领检查：没有活动世界、找不到实体、未认领、正文未读完都是未绑定（null）；不在主线程、读档失败是拒绝。
        MinecraftServer server = HumanoidFabric.server();
        if (server == null) {
            return null;
        }
        if (!server.isSameThread()) {
            throw new Rejected(MeridianMessages.FailureCode.ACCESS_DENIED);
        }
        LivingEntity entity = findSubject(subjectId);
        if (entity == null) {
            return null;
        }
        HumanoidSpecies species = HumanoidSpeciesHooks.claimed(entity).orElse(null);
        if (species == null) {
            return null;
        }
        HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
        if (!HumanoidFabric.isReady() || access.meridian$humanoidLoadFailed()) {
            // 世界账本或此实体的身体读档失败都属于宿主错误，不能退回原版 HP。
            throw new Rejected(MeridianMessages.FailureCode.INTERNAL_ERROR);
        }
        if (access.meridian$humanoidLoading()) {
            // 实体正文尚未读完时不允许附属抢先创建身体。
            return null;
        }
        return new Subject(entity, species);
    }

    private static LivingEntity findSubject(String subjectId) {
        // 非 UUID 身份保持未绑定语义，查找范围仅限已加载的实体。
        UUID entityId;
        try {
            entityId = UUID.fromString(subjectId);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return HumanoidFabric.findEntity(entityId);
    }

    private static HealthHostResponse handleBoundEntity(HealthHostRequest request, HealthHostResponse.Builder response,
                                            LivingEntity entity, HumanoidSpecies species) {
        // 绑定后先推进时间，再执行做功或健康效果（查询已走 inspect）；异常仍映射到公开失败码。
        try {
            BodyMessages.TimeCursor now = HumanoidFabric.now();
            HumanoidBodyState state = bodyState(entity, species, now);
            HumanoidFabric.enqueueRelease(entity, state.settle(now));
            if (request.hasExertion()) {
                state.exert(request.getExertion(), now);
                return response.setBody(state.snapshot()).build();
            }
            if (!request.hasEffect()) {
                return failure(response, MeridianMessages.FailureCode.INVALID_REQUEST);
            }
            boolean hadHealthReceipt = state.healthReceipt(request.getRequestId()).isPresent();
            boolean mayKill = mayKill(request);
            HumanoidFabric.enqueueRelease(entity, state.apply(request.getEffect(), now));
            if (mayKill && !hadHealthReceipt) {
                HumanoidTechniqueHost.damaged(entity);
            }
            var receipt = state.healthReceipt(request.getRequestId());
            if (receipt.isPresent()) {
                response.setHealth(receipt.get());
            }
            return response.setBody(state.snapshot()).build();
        } catch (HumanoidBodyState.HumanoidHealthFailure rejected) {
            return failure(response, rejected.code());
        } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
            return failure(response, unavailable.code());
        } catch (RuntimeException failure) {
            HumanoidFabric.report(entity, failure);
            return failure(response, MeridianMessages.FailureCode.INTERNAL_ERROR);
        }
    }

    private static boolean mayKill(HealthHostRequest request) {
        // 只有真实伤害或可信死亡确认可能让身体死亡；治疗和疲劳恢复不结束施放。
        var command = request.getEffect().getBodyCommand();
        return command.hasDamageBody() || command.hasConfirmBodyDeath();
    }

    static boolean bodyUsable(LivingEntity entity) {
        // 读档完成且没失败才能取身体；坏档的原始标签要原样留着，不能被新出生的身体盖掉。
        var access = (HumanoidEntityAccess) entity;
        return !access.meridian$humanoidLoading() && !access.meridian$humanoidLoadFailed();
    }

    static HumanoidBodyState bodyState(LivingEntity entity, HumanoidSpecies species,
                                               BodyMessages.TimeCursor now) {
        // 已绑定身体直接复用；缓存 NBT 优先恢复，只有没有快照时才查询区域并生成身体。
        HumanoidEntityAccess access = (HumanoidEntityAccess) entity;
        if (!bodyUsable(entity)) {
            throw new IllegalStateException("类人实体身体还在读档或读档失败，不能另生新身体 subject="
                    + entity.getStringUUID());
        }
        HumanoidBodyState existing = access.meridian$humanoidBody();
        if (existing != null) {
            HumanoidFabric.enqueueRelease(entity,
                    existing.selectDimension(entity.level().dimension().identifier().toString(), now));
            return existing;
        }
        byte[] saved = access.meridian$humanoidSavedBody();
        UUID entityId = entity.getUUID();
        HumanoidBodyState created;
        if (saved != null && saved.length > 0) {
            var savedBody = new HumanoidBodyState.SavedBody(access.meridian$humanoidSavedOwner(), saved,
                    access.meridian$humanoidSavedReceipts(), access.meridian$humanoidSavedRegionSource());
            created = HumanoidBodyState.restore(entityId, savedBody, now, species);
            var savedDebt = access.meridian$humanoidSavedRegionDebt();
            if (savedDebt != null) {
                created.regionDebt(HumanoidRegionDebt.load(savedDebt));
            }
            String dimensionId = entity.level().dimension().identifier().toString();
            if (access.meridian$dimensionTransferred()) {
                HumanoidFabric.enqueueRelease(entity, created.selectDimension(dimensionId, now));
            } else {
                created.beginUnloadResume();
                long loadedAtMillis = access.meridian$loadedAtMillis();
                if (loadedAtMillis == HumanoidEntityAccess.NO_LOAD_TIMESTAMP) {
                    loadedAtMillis = now.getElapsedMillis();
                }
                BodyMessages.TimeCursor loadedAt = now.toBuilder()
                        .setElapsedMillis(loadedAtMillis)
                        .build();
                HumanoidTechniqueHost.resumeGuard(entity, created, loadedAtMillis);
                created.resumeAfterUnload(loadedAt, dimensionId);
            }
        } else {
            var region = HumanoidFabric.region(entity);
            long worldSeed = ((ServerLevel) entity.level()).getSeed();
            // 带档位标签的按标签那一档出生，没带的照自然抽档；结构 NBT、命令放出来的生人靠这个定档。
            HumanoidTier tagged = HumanoidTier.tagged(entity.entityTags()).orElse(null);
            var plan = HumanoidBirthPlan.of(access, species);
            var subject = new HumanoidBodyState.BirthSubject(species, entityId, tagged,
                    HumanoidBodyState.BirthGrade.ORDINARY, plan);
            created = HumanoidBodyState.born(subject, worldSeed, region, now);
            created.selectDimension(entity.level().dimension().identifier().toString(), now);
            BirthVolumes.select(entity, species, created);
            var tier = HumanoidTier.of(created.snapshot());
            HumanoidWayfarerWeapons.equipAtBirth(entity, tier);
            BirthOutfits.dressAtBirth(entity, species, tier);
            BirthKits.giveAtBirth(entity);
        }
        access.meridian$humanoidBody(created);
        HumanoidRegionDebts.track(entity, created);
        return created;
    }

    private static HealthHostResponse unbound(HealthHostResponse.Builder response) {
        // 无活动世界、未认领或实体正文尚在读取时使用未绑定响应。
        return response.setUnbound(true /* unbound */).build();
    }

    private static HealthHostResponse failure(HealthHostResponse.Builder response,
                                              MeridianMessages.FailureCode code) {
        // 失败保留公开失败枚举；不把异常堆栈或策略实现返回给伤害/治疗附属。
        MeridianMessages.RequestFailure failure = MeridianMessages.RequestFailure.newBuilder()
                .setCode(code)
                .build();
        return response.setFailure(failure).build();
    }
}
