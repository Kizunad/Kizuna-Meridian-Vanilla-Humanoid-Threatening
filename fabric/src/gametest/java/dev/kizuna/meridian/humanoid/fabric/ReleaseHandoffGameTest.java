package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.persistence.DurableStateFile;

import dev.kizuna.meridian.core.Qi;
import dev.kizuna.meridian.core.QiInventory;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.EnvironmentHostRequest;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.EnvironmentHostResponse;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.RegionQuery;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.RegionRelease;
import dev.kizuna.meridian.human.protocol.pb.EnvironmentHostMessages.ReleaseResult;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.server.EnvironmentHostEntrypoint;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static dev.kizuna.meridian.humanoid.fabric.HumanoidGameTestTicks.DEFAULT_TIMEOUT;

/** 整体回归：经公开字节入口交接，分别注入响应丢失和两端文件写入失败。 */
public final class ReleaseHandoffGameTest {
    private static final double RELEASE_AMOUNT = 4;
    private static final double RELEASE_DENSITY = 0.01;
    private static final int LOST_RESPONSE_COUNT = 2;
    private static final int HANDOFF_TICKS = 4;
    private static final long SLOW_WRITE_MILLIS = 300;
    private static final long NANOS_PER_MILLI = 1_000_000;
    private static final int ACK_WAIT_TICKS = 40;
    private static final int CREDIT_WINDOW_TICKS = 600;
    private static final int FORGET_TEST_LIMIT = 750;
    /**
     * 交接区域放在测试结构以外的远处，每笔释放按自己的 ID 落进一格新区域。
     * 区域供给窗从建区时起算 30 秒，到期才把待入账并进库存；新区域在用例的几 tick 内不会到期。
     * 共用的区域窗口相位不定，到期点落在受理和写盘之间时，文件里只剩已入账的库存、没有待入账记录。
     */
    private static final int HANDOFF_REGION_ORIGIN = 1_000_000;
    private static final int HANDOFF_REGION_SPACING = 256;
    private static final int HANDOFF_REGION_SLOTS = 100_000;

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_directory_unsupported")
    public void unsupportedDirectorySyncPersistsSenderDeletionBeforeForget(GameTestHelper context) throws Exception {
        // 同一 Windows 能力路径也必须保存发送端删除与待遗忘事实。
        RegionRelease release = release(context);
        HumanoidWorldState sender = new HumanoidWorldState(DurableStateFile.DirectorySync.UNSUPPORTED);
        Field pending = HumanoidWorldState.class.getDeclaredField("pending");
        pending.setAccessible(true /* allowAccess */);
        @SuppressWarnings("unchecked")
        List<RegionRelease> queue = (List<RegionRelease>) pending.get(sender);
        queue.add(release);
        Path file = Files.createTempDirectory(Path.of("."), "sender-windows-").resolve("sender.dat");
        sender.bind(file);
        sender.retry();
        later(context, () -> {
            sender.retry();
            sender.awaitWrites();
            context.assertTrue(!sender.isDirty(), "目录不支持导致发送端保存失败");
            var saved = AuditReproSupport.read(file).getCompoundOrEmpty("data");
            context.assertTrue(saved.getListOrEmpty("pending").isEmpty()
                    && saved.getListOrEmpty("pending_forget").size() == 1,
                    "发送端没有持久保存删除与待遗忘 ID");
            context.succeed();
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_directory_unsupported")
    public void handoffWriteLeavesServerThreadBeforeDiskFinishes(GameTestHelper context) throws Exception {
        // 交接确认后的账本写盘交给写盘线程：盘慢时每次 retry 照样立刻返回，确认时 dirty 还留着；
        // 写完以后文件里是删除原请求、记下待遗忘 ID 的那一份。
        RegionRelease release = release(context);
        var slowDisk = Executors.newSingleThreadExecutor();
        Executor slow = task -> slowDisk.execute(() -> {
            sleepQuietly(SLOW_WRITE_MILLIS);
            task.run();
        });
        HumanoidWorldState sender = new HumanoidWorldState(DurableStateFile.DirectorySync.UNSUPPORTED, slow);
        Field pending = HumanoidWorldState.class.getDeclaredField("pending");
        pending.setAccessible(true /* allowAccess */);
        @SuppressWarnings("unchecked")
        List<RegionRelease> queue = (List<RegionRelease>) pending.get(sender);
        queue.add(release);
        Path file = Files.createTempDirectory(Path.of("."), "sender-async-").resolve("sender.dat");
        sender.bind(file);
        pumpHandoff(context, sender, new HandoffWatch(slowDisk, file), ACK_WAIT_TICKS);
    }

    /** 慢盘交接用例的观测：每次 retry 最多占了主线程多久，以及有没有见到「已确认、还在写」的状态。 */
    private static final class HandoffWatch {
        private final java.util.concurrent.ExecutorService disk;
        private final Path file;
        private long maxBlockedMillis;
        private boolean sawWriteInFlight;

        private HandoffWatch(java.util.concurrent.ExecutorService disk, Path file) {
            // 慢盘线程在用例结束时关掉。
            this.disk = disk;
            this.file = file;
        }
    }

    private static void pumpHandoff(GameTestHelper context, HumanoidWorldState sender, HandoffWatch watch,
                                    int ticksLeft) {
        // 像服务端那样每 tick retry 一次并计时，直到接收端确认；确认那一刻写盘应当还在写盘线程上。
        long started = System.nanoTime();
        sender.retry();
        watch.maxBlockedMillis = Math.max(watch.maxBlockedMillis, (System.nanoTime() - started) / NANOS_PER_MILLI);
        boolean acknowledged;
        try {
            acknowledged = AuditReproSupport.pending(sender).isEmpty();
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("读不了发送端队列：" + failure, failure);
        }
        if (!acknowledged && ticksLeft > 0) {
            context.runAfterDelay(1, () -> pumpHandoff(context, sender, watch, ticksLeft - 1));
            return;
        }
        context.assertTrue(acknowledged, "接收端迟迟没有确认真实释放");
        watch.sawWriteInFlight = sender.isDirty();
        // 测试这边等写盘线程写完（GameTest 的 tick 很快，按 tick 数等量不出慢盘的时间）。
        sender.awaitWrites();
        watch.disk.shutdown();
        context.assertTrue(watch.maxBlockedMillis < SLOW_WRITE_MILLIS / 2,
                "交接写盘仍在主线程等待：retry 最长用了 " + watch.maxBlockedMillis + " ms");
        context.assertTrue(watch.sawWriteInFlight, "确认以后 dirty 已经清了，写盘没有离开主线程");
        context.assertTrue(!sender.isDirty(), "写盘线程写完以后仍是 dirty");
        CompoundTag saved;
        try {
            saved = AuditReproSupport.read(watch.file).getCompoundOrEmpty("data");
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("读不了发送端账本：" + failure, failure);
        }
        context.assertTrue(saved.getListOrEmpty("pending").isEmpty()
                && saved.getListOrEmpty("pending_forget").size() == 1,
                "写盘线程没有持久保存删除与待遗忘 ID");
        context.succeed();
    }

    private static void sleepQuietly(long millis) {
        // 模拟慢盘；被打断时恢复中断标记，照常写盘。
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_memory")
    public void acceptanceAndDuplicateWithoutPersistenceKeepSenderRecord(GameTestHelper context) throws Exception {
        // 明确的内存受理响应不能授权删除，duplicate 也不能替代 persisted。
        RegionRelease release = release(context);
        HumanoidWorldState sender = queued(release);
        Field binding = binding();
        Object delegate = binding.get(null);
        var duplicate = ReleaseResult.newBuilder()
                .setDuplicate(true /* duplicate */)
                .build();
        try {
            for (ReleaseResult result : List.of(ReleaseResult.getDefaultInstance(), duplicate)) {
                Function<byte[], byte[]> reply = payload -> acceptedResponse(payload, result);
                binding.set(null, reply);
                sender.retry();
                context.assertTrue(AuditReproSupport.pending(sender).equals(List.of(release)),
                        "没有持久化确认却删除了原请求");
            }
        } finally {
            binding.set(null, delegate);
        }
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_lost_response")
    public void lostInitialAndDuplicateResponsesAndUnsavedDeletionRetrySafely(GameTestHelper context) throws Exception {
        // 首次受理响应丢失，tick 末保存后的重复响应也丢失，发送端持续保留原请求。
        RegionRelease release = release(context);
        HumanoidWorldState sender = queued(release);
        CompoundTag oldSenderFile = sender.save(new CompoundTag());
        Field binding = binding();
        @SuppressWarnings("unchecked")
        Function<byte[], byte[]> delegate = (Function<byte[], byte[]>) binding.get(null);
        try {
            Function<byte[], byte[]> loseResponse = payload -> discardResponse(delegate, payload);
            binding.set(null, loseResponse);
            sender.retry();
            context.assertTrue(AuditReproSupport.pending(sender).equals(List.of(release)), "首次响应丢失后丢记录");
        } finally {
            binding.set(null, delegate);
        }
        later(context, () -> verifyLostDuplicate(context, sender, release, oldSenderFile));
    }

    private static void verifyLostDuplicate(GameTestHelper context, HumanoidWorldState sender,
                                            RegionRelease release, CompoundTag oldSenderFile) throws Exception {
        // tick 末写盘后丢失重复响应，旧发送文件重放仍只能取回同一笔确认。
        Field binding = binding();
        @SuppressWarnings("unchecked")
        Function<byte[], byte[]> delegate = (Function<byte[], byte[]>) binding.get(null);
        try {
            binding.set(null, (Function<byte[], byte[]>) payload -> discardResponse(delegate, payload));
            for (int attempt = 0; attempt < LOST_RESPONSE_COUNT; attempt++) {
                sender.retry();
                context.assertTrue(AuditReproSupport.pending(sender).equals(List.of(release)), "重复响应丢失后丢记录");
                assertOneDurableCredit(context, release);
            }
        } finally {
            binding.set(null, delegate);
        }
        sender.retry();
        context.assertTrue(AuditReproSupport.pending(sender).isEmpty(), "持久确认后未删除队列");
        HumanoidWorldState restored = HumanoidWorldState.read(oldSenderFile);
        restored.retry();
        context.assertTrue(AuditReproSupport.pending(restored).isEmpty(), "发送端旧队列无法安全重放");
        assertOneDurableCredit(context, release);
        context.succeed();
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_receiver_failure")
    public void receiverWriteFailureDoesNotConfirmAndKeepsSenderRecord(GameTestHelper context) throws Exception {
        // 临时路径被目录占用时，真实 Human 服务不能确认持久化，旧正式文件保持完整。
        RegionRelease release = release(context);
        HumanoidWorldState sender = queued(release);
        Path humanFile = AuditReproSupport.worldFile(context, AuditReproSupport.HUMAN_FILE);
        AuditReproSupport.save(AuditReproSupport.human(), humanFile);
        byte[] original = Files.readAllBytes(humanFile);
        Path blocked = humanFile.resolveSibling(humanFile.getFileName() + ".tmp");
        Files.createDirectory(blocked);
        EnvironmentHostResponse accepted = exchange(release);
        context.assertTrue(accepted.hasReleased() && !accepted.getReleased().getPersisted(), "受理不应同步写盘");
        later(context, () -> {
            try {
                sender.retry();
                context.assertTrue(AuditReproSupport.pending(sender).equals(List.of(release)), "写盘失败后删除队列");
                context.assertTrue(Arrays.equals(original, Files.readAllBytes(humanFile)), "失败写入损坏 Human 文件");
                context.assertTrue(AuditReproSupport.human().isDirty(), "接收端写入失败清除了 dirty");
            } finally {
                Files.delete(blocked);
            }
            later(context, () -> {
                sender.retry();
                context.assertTrue(AuditReproSupport.pending(sender).isEmpty(), "接收端恢复后未完成交接");
                assertOneDurableCredit(context, release);
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = DEFAULT_TIMEOUT, environment = "meridian_humanoid_test:handoff_sender_failure")
    public void senderDeletionWriteFailureKeepsReplayableOldFile(GameTestHelper context) throws Exception {
        // 删除保存失败后保留原始文件；重新加载旧请求也只能得到原释放的持久化确认。
        RegionRelease release = release(context);
        HumanoidWorldState sender = queued(release);
        Path directory = Files.createTempDirectory(Path.of("."), "sender-persistence-");
        Path file = directory.resolve("sender.dat");
        AuditReproSupport.save(sender, file);
        byte[] oldFile = Files.readAllBytes(file);
        sender.retry();
        later(context, () -> verifySenderFailure(context, sender, release, file, oldFile));
    }

    private static void verifySenderFailure(GameTestHelper context, HumanoidWorldState sender,
                                            RegionRelease release, Path file, byte[] oldFile) throws Exception {
        // 收到确认后阻止发送端保存，重复 retry 仍不能授权对端遗忘。
        sender.retry();
        context.assertTrue(AuditReproSupport.pending(sender).isEmpty(), "接收端未确认真实释放");
        Path blocked = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectory(blocked);
        try {
            sender.save(file.toFile());
            context.assertTrue(sender.isDirty(), "发送端保存失败清除了 dirty");
            context.assertTrue(Arrays.equals(oldFile, Files.readAllBytes(file)), "发送端旧队列文件被截断");
            assertNoForgetBeforeSave(context, sender);
        } finally {
            Files.delete(blocked);
        }
        HumanoidWorldState restored = HumanoidWorldState.read(
                AuditReproSupport.read(file).getCompoundOrEmpty("data"));
        context.assertTrue(AuditReproSupport.pending(restored).equals(List.of(release)), "没有从文件恢复原请求");
        restored.retry();
        context.assertTrue(AuditReproSupport.pending(restored).isEmpty(), "旧请求重放未成功");
        assertOneDurableCredit(context, release);
        sender.save(file.toFile());
        context.assertTrue(!sender.isDirty(), "发送端磁盘恢复后未保存删除");
        context.succeed();
    }

    @GameTest(environment = "meridian_humanoid_test:handoff_forget",
            maxTicks = FORGET_TEST_LIMIT)
    public void durableForgetRetriesLostResponsesAndReclaimsBothFiles(GameTestHelper context) throws Exception {
        // 本地删除及待遗忘先提交，Human 入账后才回收，遗忘响应丢失仍保留重试事实。
        var position = RegionQuery.newBuilder().setDimensionId("minecraft:the_nether").build();
        RegionRelease release = release(context).toBuilder().setPosition(position).build();
        HumanoidWorldState sender = queued(release);
        Path file = Files.createTempDirectory(Path.of("."), "sender-forget-").resolve("sender.dat");
        sender.bind(file);
        AuditReproSupport.save(sender, file);
        sender.retry();
        later(context, () -> {
            sender.retry();
            sender.awaitWrites();
            context.assertTrue(AuditReproSupport.pending(sender).isEmpty(), "确认后未转为待遗忘");
            CompoundTag saved = AuditReproSupport.read(file).getCompoundOrEmpty("data");
            context.assertTrue(saved.getListOrEmpty("pending").isEmpty()
                    && saved.getListOrEmpty("pending_forget").size() == 1,
                    "没有先持久删除原请求并保存待遗忘 ID");
            context.assertTrue(AuditReproSupport.humanHasRelease(AuditReproSupport.human(), release.getReleaseId()),
                    "尚未发送遗忘却删除去重事实");
            context.runAfterDelay(CREDIT_WINDOW_TICKS, () -> {
                try {
                    verifyForgetResponses(context, sender, release, file);
                } catch (Exception failure) {
                    throw new IllegalStateException("遗忘回归失败", failure);
                }
            });
        });
    }

    private static void verifyForgetResponses(GameTestHelper context, HumanoidWorldState sender,
                                              RegionRelease release, Path file) throws Exception {
        // 先触发删除，再等 tick 末保存；首次删除响应尚未确认，发送端继续持有待遗忘。
        Field binding = binding();
        Object original = binding.get(null);
        try {
            binding.set(null, (Function<byte[], byte[]>) payload -> {
                throw new IllegalStateException("注入遗忘请求未送达");
            });
            sender.retry();
            context.assertTrue(AuditReproSupport.humanHasRelease(AuditReproSupport.human(), release.getReleaseId()),
                    "未送达的遗忘请求改变了接收端");
        } finally {
            binding.set(null, original);
        }
        sender.retry();
        later(context, () -> verifyLostForgetResponse(context, sender, release, file));
    }

    private static void verifyLostForgetResponse(GameTestHelper context, HumanoidWorldState sender,
                                                 RegionRelease release, Path file) throws Exception {
        // 删除已落盘后的响应丢失，只重试遗忘；重启不能重新构造原释放。
        Field binding = binding();
        @SuppressWarnings("unchecked")
        Function<byte[], byte[]> delegate = (Function<byte[], byte[]>) binding.get(null);
        try {
            binding.set(null, (Function<byte[], byte[]>) payload -> discardResponse(delegate, payload));
            sender.retry();
            context.assertTrue(!AuditReproSupport.humanFileHasRelease(context, release.getReleaseId()),
                    "接收端去重项未持久删除");
            context.assertTrue(sender.save(new CompoundTag())
                    .getListOrEmpty("pending_forget").size() == 1, "丢响应后丢待遗忘 ID");
        } finally {
            binding.set(null, delegate);
        }
        sender.awaitWrites();
        HumanoidWorldState restored = HumanoidWorldState.read(
                AuditReproSupport.read(file).getCompoundOrEmpty("data"));
        restored.bind(file);
        restored.retry();
        restored.awaitWrites();
        context.assertTrue(AuditReproSupport.read(file).getCompoundOrEmpty("data")
                .getListOrEmpty("pending_forget").isEmpty(), "重启重试未回收发送文件");
        context.assertTrue(HumanoidFabric.forgetRelease(release.getReleaseId()), "重复遗忘不幂等");
        context.succeed();
    }

    private static void assertNoForgetBeforeSave(GameTestHelper context, HumanoidWorldState sender) throws Exception {
        // 直接统计公开请求，不能仅依赖接收端尚未入账而拒绝删除来掩盖发送顺序错误。
        Field binding = binding();
        @SuppressWarnings("unchecked")
        Function<byte[], byte[]> delegate = (Function<byte[], byte[]>) binding.get(null);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try {
            binding.set(null, (Function<byte[], byte[]>) payload -> {
                try {
                    if (EnvironmentHostRequest.parseFrom(payload).hasForgetRelease()) {
                        calls.incrementAndGet();
                    }
                } catch (com.google.protobuf.InvalidProtocolBufferException invalid) {
                    throw new IllegalArgumentException("测试请求无法解码", invalid);
                }
                return delegate.apply(payload);
            });
            sender.retry();
            context.assertTrue(calls.get() == 0, "本地删除未持久化就发送遗忘");
        } finally {
            binding.set(null, delegate);
        }
    }

    private static RegionRelease release(GameTestHelper context) {
        // 使用真实维度、独立 ID 和独立的新区域，不借助实体生命周期生成额外的测试释放。
        UUID id = UUID.randomUUID();
        int slot = Math.floorMod(id.getLeastSignificantBits(), HANDOFF_REGION_SLOTS);
        var position = RegionQuery.newBuilder()
                .setDimensionId(context.getLevel().dimension().identifier().toString())
                .setBlockX(HANDOFF_REGION_ORIGIN + slot * HANDOFF_REGION_SPACING)
                .setBlockZ(HANDOFF_REGION_ORIGIN)
                .build();
        var qi = new QiInventory(List.of(new Qi(Qi.QiAttribute.of("qi_variants:wither"),
                RELEASE_AMOUNT, RELEASE_DENSITY)));
        return RegionRelease.newBuilder()
                .setReleaseId("gametest:handoff:" + id)
                .setPosition(position)
                .setReleasedQi(BodyProtobuf.toInventory(qi))
                .build();
    }

    private static HumanoidWorldState queued(RegionRelease release) {
        // 按生产存档格式恢复一笔独立队列，重试仍走实际 Humanoid 与 Human 接线。
        var pending = new ListTag();
        pending.add(new ByteArrayTag(release.toByteArray()));
        var nbt = new CompoundTag();
        nbt.putLong("next_sequence", 1);
        nbt.put("pending", pending);
        nbt.put("pending_forget", new ListTag());
        return HumanoidWorldState.read(nbt);
    }

    private static void later(GameTestHelper context, CheckedAction action) {
        // 留出受理、tick 末合并保存与下一轮重试的时间，异常仍使测试失败。
        context.runAfterDelay(HANDOFF_TICKS, () -> {
            try {
                action.run();
            } catch (Exception failure) {
                throw new IllegalStateException("释放交接回归失败：" + failure, failure);
            }
        });
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }

    private static Field binding() throws ReflectiveOperationException {
        // 仅测试替换公开入口的响应传输，不读取或改写 Human 私有账本。
        Object endpoint = FabricLoader.getInstance().getEntrypoints("meridian_environment_host", Object.class).get(0);
        Field field = endpoint.getClass().getDeclaredField("delegate");
        field.setAccessible(true /* allowAccess */);
        return field;
    }

    private static EnvironmentHostResponse exchange(RegionRelease release) throws Exception {
        // 失败码必须来自注册的真实字节入口，不能直接调用接收端内部方法代替；入口按 Framework 接口类型取出。
        EnvironmentHostEntrypoint endpoint = FabricLoader.getInstance()
                .getEntrypoints("meridian_environment_host", EnvironmentHostEntrypoint.class).get(0);
        var request = EnvironmentHostRequest.newBuilder()
                .setProtocolVersion(1)
                .setRequestId(UUID.randomUUID().toString())
                .setRelease(release)
                .build();
        byte[] response = endpoint.exchange(request.toByteArray());
        return EnvironmentHostResponse.parseFrom(response);
    }

    private static byte[] acceptedResponse(byte[] payload, ReleaseResult result) {
        // 注入只有受理语义的响应，保持正常的协议版本和请求关联。
        try {
            var request = EnvironmentHostRequest.parseFrom(payload);
            return EnvironmentHostResponse.newBuilder()
                    .setProtocolVersion(1)
                    .setRequestId(request.getRequestId())
                    .setReleased(result)
                    .build()
                    .toByteArray();
        } catch (com.google.protobuf.InvalidProtocolBufferException invalid) {
            throw new IllegalArgumentException("测试请求无法解码", invalid);
        }
    }

    private static byte[] discardResponse(Function<byte[], byte[]> delegate, byte[] payload) {
        // 接收端先完成真实调用，再在返回调用方前断开响应。
        delegate.apply(payload);
        throw new IllegalStateException("注入释放响应丢失");
    }

    private static void assertOneDurableCredit(GameTestHelper context, RegionRelease release) throws Exception {
        // 读取真实正式文件，验证未完成交接的去重事实与待入账数量各只有一笔。
        CompoundTag saved = AuditReproSupport.read(AuditReproSupport.worldFile(context,
                AuditReproSupport.HUMAN_FILE)).getCompoundOrEmpty("data");
        ListTag ids = saved.getListOrEmpty("release_ids");
        assertOneSavedRequest(context, release, ids);
        ListTag credits = saved.getListOrEmpty("pending_credits");
        assertOneSavedCredit(context, release, credits);
    }

    private static void assertOneSavedRequest(GameTestHelper context, RegionRelease release, ListTag ids)
            throws Exception {
        // 去重项必须保存完整原请求，重复发送不能扩增相同 ID。
        int matchingIds = 0;
        for (int index = 0; index < ids.size(); index++) {
            var request = RegionRelease.parseFrom(
                    ids.getCompoundOrEmpty(index).getByteArray("request").orElse(new byte[0]));
            if (request.getReleaseId().equals(release.getReleaseId())) {
                context.assertTrue(request.equals(release), "保存的原请求内容改变");
                matchingIds++;
            }
        }
        context.assertTrue(matchingIds == 1, "同一释放的去重事实应为 1 笔，实际 " + matchingIds + " 笔");
    }

    private static void assertOneSavedCredit(GameTestHelper context, RegionRelease release, ListTag credits) {
        // 待入账明细必须与原库存完全一致，不能因重复响应丢失再次排队。
        int matchingCredits = 0;
        for (int index = 0; index < credits.size(); index++) {
            CompoundTag credit = credits.getCompoundOrEmpty(index);
            if (credit.getStringOr("release_id", "").equals(release.getReleaseId())) {
                byte[] qi = credit.getByteArray("qi").orElse(new byte[0]);
                context.assertTrue(Arrays.equals(qi, release.getReleasedQi().toByteArray()),
                        "待入账库存与原请求不同");
                matchingCredits++;
            }
        }
        context.assertTrue(matchingCredits == 1, "同一释放的待入账记录应为 1 笔，实际 " + matchingCredits + " 笔");
    }
}
