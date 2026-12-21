package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.human.fabric.HumanGuardStamina;
import dev.kizuna.meridian.human.server.HumanTechniqueAnimations.GuardStyle;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.BodyCommand;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.FailureCode;
import dev.kizuna.meridian.protocol.pb.MeridianMessages.RequestFailure;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.AiRole;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.ActiveCast;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.CastPhase;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.GuardStamina;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueEffect;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueReference;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.MovementAction;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.PresentationAction;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueActivityCommit;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueDefinition;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueHostRequest;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueHostResponse;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueProgress;
import dev.kizuna.meridian.technique.server.TechniqueBodyStamp;
import dev.kizuna.meridian.technique.server.TechniqueCastEnded;
import dev.kizuna.meridian.technique.server.TechniqueErrors;
import dev.kizuna.meridian.technique.server.TechniqueForecasts;
import dev.kizuna.meridian.technique.server.TechniqueHost;
import dev.kizuna.meridian.technique.server.TechniqueHostEntrypoint;
import dev.kizuna.meridian.technique.server.TechniqueProtocol;
import dev.kizuna.meridian.technique.server.TechniqueRecoveryHost;
import dev.kizuna.meridian.technique.server.TechniqueService;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.LivingEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 类人生物的可信功法入口，活动、知识和冷却均随原身体保存。 */
public final class HumanoidTechniqueHost implements TechniqueHostEntrypoint {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/volumes");
    private static final Map<UUID, Session> sessions = new HashMap<>();
    /** 已经记过「学不了」的（生人类型、卷、原因），同一组合不重复刷日志；只在服务线程用，停服清空。 */
    private static final Set<List<String>> DENIED_VOLUMES = new HashSet<>();
    /** 进程内 inspect 用的固定请求：只表示「查询」，实体由参数给出，请求号不经协议回显。 */
    private static final TechniqueHostRequest LOCAL_INSPECT = TechniqueHostRequest.newBuilder()
            .setRequestId("humanoid_local_inspect")
            .setInspect(true)
            .build();

    static void registerGuardCheck() {
        TechniqueFabric.SERVICE_STARTED.register(service -> service.addCastCheck((id, request) -> {
            var reference = request.getTechnique();
            var rules = staminaRules(service, reference);
            if (rules.isEmpty()) {
                return Optional.empty();
            }
            var entity = HumanoidFabric.findEntity(id);
            if (entity == null || !HumanoidFabric.isClaimed(entity)) {
                return Optional.empty();
            }
            var body = prepare(entity).body().currentBody();
            return HumanGuardStamina.rejection(body, reference.getId(), rules.get());
        }));
    }

    static void registerCastListeners() {
        TechniqueFabric.CAST_ENDED.register(HumanoidTechniqueHost::castEnded);
        TechniqueFabric.SERVICE_STARTED.register(service -> service.addCastStateListener(
                HumanoidTechniqueHost::guardRecovery));
        VanillaDamageFabric.registerDamageObserver(HumanoidTechniqueHost::guardHit);
    }

    private static void guardRecovery(TechniqueService.CastStateChanged event) {
        var active = event.active();
        if (event.phase() != CastPhase.RECOVERING || !active.hasSustained()) {
            return;
        }
        var session = sessions.get(event.entityUuid());
        if (session != null) {
            var guard = session.effects().presentation.guardFor(active.getRequest().getCastId());
            if (guard != null) {
                guard.recover(active.getSustained());
            }
        }
    }

    private static void guardHit(VanillaDamageFabric.DamageEvent event) {
        // 判定后的换兵、碎裂与破防都可能早于通知；受击样式只认该击回执。
        var input = event.input();
        var contact = input.guarded();
        if (contact.isEmpty() || event.bodyDead()) {
            return;
        }
        var session = sessions.get(event.target().getUUID());
        var state = contact.orElseThrow();
        if (session == null || !state.bodyId().equals(event.result().body().getId())) {
            return;
        }
        String castId = state.castId();
        var guard = session.effects().presentation.guardFor(castId);
        var active = session.body().techniqueProgress().getActiveCast();
        if (guard != null && castId.equals(active.getRequest().getCastId())
                && !active.getSustained().getExhausted()) {
            GuardStyle contactStyle = input.weaponGuarded() ? GuardStyle.WEAPON : GuardStyle.ARMS;
            guard.hit(contactStyle);
        }
    }

    private static void castEnded(TechniqueCastEnded event) {
        Session session = sessions.get(event.entityUuid());
        if (session == null) {
            return;
        }
        String castId = event.castId();
        session.effects().presentation.endGuard(castId);
        if (castId.equals(session.exchangeCastId)) {
            restoreExchange(session);
        }
    }

    static Optional<GuardStamina> staminaRules(TechniqueService service, TechniqueReference reference) {
        return service.registry().find(reference).stream()
                .flatMap(definition -> definition.getEffectsList().stream())
                .filter(TechniqueEffect::hasGuard)
                .map(TechniqueEffect::getGuard)
                .filter(guard -> guard.hasStamina())
                .map(guard -> guard.getStamina())
                .findFirst();
    }

    private static boolean hasGuardStamina(HumanoidBodyState body) {
        var progress = body.techniqueProgress();
        boolean holding = progress.getActiveCast().getSustained().getGuard().hasStamina();
        boolean previousGuard = progress.hasLastCast()
                && staminaRules(TechniqueFabric.service(), progress.getLastCast().getTechnique()).isPresent();
        boolean breakRecorded = !progress.getGuardBreakEndsMap().isEmpty();
        return holding || previousGuard || breakRecorded;
    }

    static void resumeGuard(LivingEntity entity, HumanoidBodyState body, long now) {
        // 健康查询也可能是读档后的第一个入口，在发布身体前结清离线时间并清理旧守式。
        if (hasGuardStamina(body)) {
            var released = body.resumeGuard(now);
            if (body.techniqueProgress().getActiveCast().getSustained().getGuard().hasStamina()) {
                recover(entity, new Session(body, new HumanoidTechniqueEffects(entity)));
            }
            HumanoidFabric.enqueueRelease(entity, released);
        }
    }

    public static void settleGuardIfNeeded(LivingEntity entity, HumanoidBodyState body) {
        if (HumanoidFabric.isReady() && !HumanoidFabric.isStopping() && hasGuardStamina(body)) {
            HumanoidFabric.enqueueRelease(entity, body.settle(HumanoidFabric.now()));
            // 存盘时也走这里：守式付账放出的元跟着交掉，不留在没写进 NBT 的内存里。
            HumanoidActivityReleases.flush(entity, body);
        }
    }

    @Override
    public byte[] exchange(byte[] payload) {
        // 只有主线程已加载、已认领且成功读档的实体能够提交功法。
        TechniqueHostRequest request = TechniqueProtocol.decodeHost(payload);
        var response = TechniqueHostResponse.newBuilder().setRequestId(request.getRequestId());
        respond(UUID.fromString(request.getEntityUuid()), request, response);
        return encode(response);
    }

    @Override
    public Optional<TechniqueProtocol.HostReply> inspect(UUID entityUuid) {
        // 进程内 inspect 与字节 inspect 走同一段认领、结清和恢复，身体直接给按版本缓存的快照。
        var response = TechniqueHostResponse.newBuilder().setRequestId(LOCAL_INSPECT.getRequestId());
        Optional<BodySnapshot> body = respond(entityUuid, LOCAL_INSPECT, response);
        return Optional.of(new TechniqueProtocol.HostReply(response.build(), body));
    }

    private static Optional<BodySnapshot> respond(UUID entityUuid, TechniqueHostRequest request,
                                                  TechniqueHostResponse.Builder response) {
        // 回执写进 response；inspect 成功时返回同一版本的身体快照，其余结果为空。
        var server = HumanoidFabric.server();
        if (server == null) {
            return unbound(response);
        }
        if (!server.isSameThread()) {
            return failure(response, FailureCode.ACCESS_DENIED);
        }
        LivingEntity entity = HumanoidFabric.findEntity(entityUuid);
        if (entity == null || !HumanoidFabric.isClaimed(entity)) {
            return unbound(response);
        }
        var access = (HumanoidEntityAccess) entity;
        if (!HumanoidFabric.isReady() || access.meridian$humanoidLoadFailed()) {
            return failure(response, FailureCode.INTERNAL_ERROR);
        }
        if (access.meridian$humanoidLoading()) {
            return unbound(response);
        }
        try {
            return execute(entity, request, response);
        } catch (TechniqueErrors.HostRejected rejected) {
            return failure(response, rejected.failure());
        } catch (HumanoidBodyState.HumanoidHealthFailure rejected) {
            return failure(response, rejected.code());
        } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
            return failure(response, unavailable.code());
        } catch (RuntimeException rejected) {
            HumanoidFabric.report(entity, rejected);
            return failure(response, FailureCode.INTERNAL_ERROR);
        }
    }

    private static Optional<BodySnapshot> execute(LivingEntity entity, TechniqueHostRequest request,
                                                  TechniqueHostResponse.Builder response) {
        // 每次查询先结清同一身体时间，恢复不补发离线伤害或冲量。
        Session session = prepare(entity);
        HumanoidBodyState body = session.body();
        if (request.hasInspect()) {
            if (body.currentBody().vitality().dead()) {
                recover(entity, session);
            }
            BodySnapshot inspected = body.inspectedBody();
            var heldItems = HumanoidWayfarerWeapons.inspect(entity);
            var facts = HumanoidTechniqueFacts.inspect(entity);
            TechniqueProtocol.validateInspectFacts(heldItems, facts);
            response.setBody(body.snapshot());
            response.setHeldItems(heldItems);
            response.setInspectFacts(facts);
            return Optional.of(inspected);
        }
        if (request.hasActivity()) {
            var result = body.applyTechnique(request);
            if (result.hasFailure()) {
                return failure(response, result.getFailure().getCode());
            }
            TechniqueActivityCommit commit = TechniqueActivityCommit.newBuilder()
                    .setRevision(result.getCommandCommitted().getRevision())
                    .setActivity(request.getActivity())
                    .build();
            response.setActivity(commit);
            return Optional.empty();
        }
        var submission = new TechniqueHost.EffectSubmission(request.getRequestId(), request.getEffect());
        session.effects().submit(submission);
        response.setEffectAccepted(true /* effectAccepted */);
        return Optional.empty();
    }

    @Override
    public Optional<TechniqueBodyStamp> bodyStamp(UUID entityUuid) {
        // 只在 inspect 会原样成功的状态下报读数；其余情况为空，功法服务退回 inspect。
        var server = HumanoidFabric.server();
        if (server == null || !server.isSameThread() || !HumanoidFabric.isReady()) {
            return Optional.empty();
        }
        LivingEntity entity = HumanoidFabric.findEntity(entityUuid);
        if (entity == null || !HumanoidFabric.isClaimed(entity)) {
            return Optional.empty();
        }
        OptionalLong clock = clockMillis(entity);
        if (clock.isEmpty()) {
            return Optional.empty();
        }
        long revision = sessions.get(entityUuid).body().currentBody().revision();
        return Optional.of(new TechniqueBodyStamp(revision, clock.getAsLong()));
    }

    static OptionalLong clockMillis(LivingEntity entity) {
        // 身体要已绑定、会话已发布、学卷已发完：这些都由 prepare 完成，缺任何一项都得走 prepare。
        var access = (HumanoidEntityAccess) entity;
        Session session = sessions.get(entity.getUUID());
        if (session == null || !session.volumesAssigned || access.meridian$humanoidLoadFailed()
                || access.meridian$humanoidLoading() || access.meridian$humanoidBody() != session.body()) {
            return OptionalLong.empty();
        }
        try {
            return session.body().projectedClockMillis(HumanoidFabric.now());
        } catch (HumanoidEnvironmentClient.Unavailable unavailable) {
            return OptionalLong.empty();
        }
    }

    static Session prepare(LivingEntity entity) {
        // 首次绑定先恢复再发布会话，学卷递归查询只读取已发布的同一会话。
        var now = HumanoidFabric.now();
        HumanoidSpecies species = HumanoidSpeciesHooks.claimed(entity).orElseThrow();
        HumanoidBodyState body = HumanoidHealthHost.bodyState(entity, species, now);
        HumanoidFabric.enqueueRelease(entity, body.settle(now));
        Session existing = sessions.get(entity.getUUID());
        if (existing != null && existing.body() == body) {
            assignVolumes(entity, existing);
            return existing;
        }
        if (existing != null) {
            existing.effects().presentation.clearGuard();
        }
        var created = new Session(body, new HumanoidTechniqueEffects(entity));
        recover(entity, created);
        var id = entity.getUUID();
        var service = TechniqueFabric.service();
        body.bindGuardRelease(snapshot -> service.pendingGuardRelease(id, snapshot));
        sessions.put(entity.getUUID(), created);
        assignVolumes(entity, created);
        return created;
    }

    private static void assignVolumes(LivingEntity entity, Session session) {
        // 学卷触发宿主递归查询时复用会话；失败保留下一次绑定的重试机会。
        if (session.volumesAssigned || session.assigning || HumanoidBrain.config() == null
                || session.body().currentBody().vitality().dead()) {
            return;
        }
        session.assigning = true;
        try {
            learnVolumes(entity, session.body());
            session.volumesAssigned = true;
        } finally {
            session.assigning = false;
        }
    }

    private static void learnVolumes(LivingEntity entity, HumanoidBodyState body) {
        // 按大脑配置的学卷表分配，概率按 UUID 分桶，不改变身体生成器原有随机调用序列；已学的卷再学不变。
        // 档位与生成命令一样从身体快照读回：凡人是游炁境界下一条经脉都没开，查的是凡人档而不是游炁档。
        // 学完按档位定起始等级，见 HumanoidPracticeLevels。
        var service = TechniqueFabric.service();
        String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        HumanoidTier tier = HumanoidTier.of(body.snapshot());
        var registry = service.registry();
        for (String volume : HumanoidBrain.config().volumes().volumes(entityId, tier, entity.getUUID(),
                id -> registry.findVolume(id).orElseThrow().getPrerequisiteVolumeIdsList())) {
            learnIfAble(service, entity, entityId, volume);
        }
        var grant = ((HumanoidEntityAccess) entity).meridian$birthVolumes();
        if (grant != null) {
            for (String volume : grant.volumes()) {
                service.learn(entity.getUUID(), volume);
            }
        }
        HumanoidPracticeLevels.start(entity, tier);
    }

    static void learnIfAble(TechniqueService service, LivingEntity entity, String entityId, String volume) {
        // 出生开的经脉是随机的，要学的卷可能要它没开的经脉（木经从不开）或更高的境界：学不了就当没这一卷，
        // 后续卷缺了前置也一样不学。按表分卷和危机头目配卷都走这里。同一种生人、同一卷、同一个原因只记一次；别的错仍照常抛出。
        try {
            service.learn(entity.getUUID(), volume);
        } catch (TechniqueService.LearningDeniedException | TechniqueService.PrerequisiteVolumeException denied) {
            if (DENIED_VOLUMES.add(List.of(entityId, volume, denied.getMessage()))) {
                LOGGER.warn("生人 {} 学不了要配给它的卷 {}，已跳过：{}", entityId, volume, denied.getMessage());
            }
        }
    }

    static boolean knowsRole(LivingEntity entity, AiRole role) {
        // 只读已发布会话的快照，不结清时间也不生成身体；没有会话或未学功法的实体视为不会。
        var registry = TechniqueFabric.service().registry();
        return publishedProgress(entity).stream()
                .flatMap(progress -> progress.getKnownList().stream())
                .flatMap(known -> registry.find(known.getTechnique()).stream())
                .anyMatch(definition -> definition.getAiHints().getSupport().getRole() == role);
    }

    static boolean hasActiveCast(LivingEntity entity) {
        // 有当前施放即真，不论这一式是否限速；同样只读已发布会话，没有会话视为不在施放。
        return publishedProgress(entity).filter(TechniqueProgress::hasActiveCast).isPresent();
    }

    static boolean castingWayfarer(LivingEntity entity) {
        // 行矢施放时要继续检查承接窗口，出手段结束前暂停导航；不改变其他功法的移动策略。
        return activeTechnique(entity).filter(id -> id.startsWith(HumanoidWayfarerAi.PREFIX)).isPresent();
    }

    static Optional<String> activeTechnique(LivingEntity entity) {
        // 当前施放的式 id；同样只读已发布会话，没有会话或不在施放时为空。
        return publishedProgress(entity).filter(TechniqueProgress::hasActiveCast)
                .map(progress -> progress.getActiveCast().getRequest().getTechnique().getId());
    }

    static boolean castingGuard(LivingEntity entity) {
        return activeCast(entity).filter(cast -> cast.getRequest().getTechnique().equals(HumanoidArmGuard.GUARD))
                .isPresent();
    }

    static boolean castingCloseStrike(LivingEntity entity) {
        // 近战打击的首击依赖施放前的距离，起手到出手段结束停止导航但继续面向当前目标。
        return activeDefinition(entity).map(HumanoidTechniqueHost::hasCloseStrike).orElse(false);
    }

    static boolean beforeRecovery(LivingEntity entity) {
        // 当前施放还没过出手段；各式的打击与放箭都在出手段结束前落下，之后只剩收式。
        // 不在施放为假；读不到身体时钟时按还在出手段处理。
        Optional<Long> activeEnd = publishedProgress(entity).filter(TechniqueProgress::hasActiveCast)
                .map(progress -> progress.getActiveCast().getActiveEndMillis());
        if (activeEnd.isEmpty()) {
            return false;
        }
        OptionalLong clock = clockMillis(entity);
        return clock.isEmpty() || clock.getAsLong() <= activeEnd.get();
    }

    static boolean beforeWarmupEnd(LivingEntity entity) {
        var warmupEnd = activeCast(entity).map(ActiveCast::getWarmupEndMillis);
        var clock = clockMillis(entity);
        return warmupEnd.isPresent() && clock.isPresent() && clock.getAsLong() < warmupEnd.get();
    }

    static Optional<ActiveCast> activeCast(LivingEntity entity) {
        return publishedProgress(entity).filter(TechniqueProgress::hasActiveCast)
                .map(TechniqueProgress::getActiveCast);
    }

    static Optional<TechniqueDefinition> activeDefinition(LivingEntity entity) {
        // 只从已发布进度读取当前式，不结清身体时间或创建新会话。
        return publishedProgress(entity).filter(TechniqueProgress::hasActiveCast)
                .flatMap(progress -> TechniqueFabric.service().registry()
                        .find(progress.getActiveCast().getRequest().getTechnique()));
    }

    private static boolean hasCloseStrike(TechniqueDefinition definition) {
        // 兵器、腿、拳掌、擒的第一下都靠起手时的站位够着；行矢另由 castingWayfarer 处理。
        return TechniqueForecasts.firstHit(definition).filter(TechniqueForecasts.FirstHit::close).isPresent();
    }

    private static Optional<TechniqueProgress> publishedProgress(LivingEntity entity) {
        // 已发布会话快照里的功法进度；没有会话时为空。
        // 直接读已提交的快照，进度按快照缓存，不为了看「在不在施放」转一遍协议。
        Session session = sessions.get(entity.getUUID());
        if (session == null) {
            return Optional.empty();
        }
        return Optional.of(session.body().techniqueProgress());
    }

    static boolean hasSession(LivingEntity entity) {
        // 是否已为该实体准备过身体会话，GameTest 与排查用。
        return sessions.containsKey(entity.getUUID());
    }

    static boolean isCasting(LivingEntity entity) {
        // 限速施放（有移动倍率的式从起手到收势）：原版近战互斥与举武器姿态用，不触发身体生成。
        Session session = sessions.get(entity.getUUID());
        return session != null && session.effects().isCasting();
    }

    static void recordExchange(LivingEntity entity, HumanoidWayfarerWeapons.Exchange exchange) {
        recordExchange(entity, exchange, null);
    }

    static void recordExchange(LivingEntity entity, HumanoidWayfarerWeapons.Exchange exchange, String castId) {
        Session session = sessions.get(entity.getUUID());
        if (session == null) {
            throw new IllegalStateException("施放换兵缺少类人会话");
        }
        session.exchange = exchange;
        session.exchangeCastId = castId;
        if (castId != null && !session.body().techniqueProgress().hasActiveCast()) {
            restoreExchange(session);
        }
    }

    static void tick() {
        for (Session session : sessions.values()) {
            if (session.exchange != null && !session.body().techniqueProgress().hasActiveCast()) {
                restoreExchange(session);
            }
            session.effects().presentation.refreshGuard();
        }
    }

    static void damaged(LivingEntity entity) {
        // 健康结算后只处理死亡，用可信恢复入口结束残留活动；受击打断由伤害附属按僵直统一判定。
        Session session = sessions.get(entity.getUUID());
        if (session != null && session.body().currentBody().vitality().dead()) {
            restoreExchange(session);
            recover(entity, session);
        }
    }

    public static void dying(LivingEntity entity) {
        // 原版死亡会在移除事件前结算装备和背囊掉落，先归还临时换出的出生兵器。
        Session session = sessions.get(entity.getUUID());
        if (session != null) {
            restoreExchange(session);
        }
    }

    static void removed(LivingEntity entity) {
        // 卸载前清理当前对象；已写出的旧 NBT 也会在下次绑定时恢复清理。
        Session session = sessions.get(entity.getUUID());
        HumanoidBrain.forget(entity.getUUID());
        if (session != null) {
            try {
                restoreExchange(session);
                // 停服开始时功法服务已经逐个取消施放、写回身体并关闭，之后世界才存盘、实体才卸载：
                // 这时再找它恢复只会抛「功法服务不可用」，每只生物一条报错。只放掉会话；身体随实体存档，万一有残留下次绑定时照旧清。
                if (!HumanoidFabric.isClaimed(entity)) {
                    session.effects().detach();
                } else if (HumanoidFabric.isReady() && !HumanoidFabric.isStopping()) {
                    settleGuardIfNeeded(entity, session.body());
                    recover(entity, session);
                }
            } finally {
                sessions.remove(entity.getUUID());
            }
        }
    }

    static void clear() {
        // 功法服务已在停服前取消全部施放，此处只释放实体引用。
        sessions.clear();
        DENIED_VOLUMES.clear();
        HumanoidBrain.clear();
    }

    private static void recover(LivingEntity entity, Session session) {
        // 恢复直连原身体，避免通过 inspect 重入同一恢复流程。
        session.effects().presentation.clearGuard();
        TechniqueFabric.service().recoverOnLoad(entity.getUUID(), new TechniqueRecoveryHost() {
            @Override
            public BodySnapshot snapshot() {
                // 直接交出当前权威快照，不建立平行状态。
                return session.body().currentBody();
            }

            @Override
            public long submitRecovery(String requestId, BodyCommand command) {
                // 恢复命令仍由 Framework 校验版本和可信身份。
                return session.body().submitRecovery(requestId, command);
            }

            @Override
            public TechniqueHost.EffectCommit submitEffect(TechniqueHost.EffectSubmission submission) {
                // 恢复只允许停止和解锁，绝不重放离线世界效果。
                var effect = submission.effect();
                if (!(effect.hasMovement() && effect.getMovement().getAction() == MovementAction.UNLOCK)
                        && !(effect.hasPresentation()
                        && effect.getPresentation().getAction() == PresentationAction.STOP)) {
                    throw new TechniqueErrors.HostRejected(FailureCode.ACCESS_DENIED);
                }
                return session.effects().submit(submission);
            }
        });
    }

    private static void restoreExchange(Session session) {
        if (session.exchange == null) {
            return;
        }
        session.exchange.restore();
        session.exchange = null;
        session.exchangeCastId = null;
    }

    private static Optional<BodySnapshot> failure(TechniqueHostResponse.Builder response, FailureCode code) {
        // 保留 Framework 原始业务失败码。
        var failure = RequestFailure.newBuilder().setCode(code).build();
        response.setFailure(failure);
        return Optional.empty();
    }

    private static Optional<BodySnapshot> unbound(TechniqueHostResponse.Builder response) {
        // 不认领：功法库据此作废路由或继续探测别的宿主。
        response.setUnbound(true /* unbound */);
        return Optional.empty();
    }

    private static byte[] encode(TechniqueHostResponse.Builder response) {
        // 所有响应经过共享协议的结构验证。
        return TechniqueProtocol.encodeHostResponse(response.build());
    }

    static final class Session {
        private final HumanoidBodyState body;
        private final HumanoidTechniqueEffects effects;
        private HumanoidWayfarerWeapons.Exchange exchange;
        private String exchangeCastId;
        private boolean volumesAssigned;
        private boolean assigning;

        private Session(HumanoidBodyState body, HumanoidTechniqueEffects effects) {
            // 只保存当前实体适配，知识和学卷提交记录始终读取身体。
            this.body = body;
            this.effects = effects;
        }

        HumanoidBodyState body() {
            // 身体引用直接指向实体唯一 Store 的封装。
            return body;
        }

        HumanoidTechniqueEffects effects() {
            // 效果身份与实体生命周期一致。
            return effects;
        }
    }
}
