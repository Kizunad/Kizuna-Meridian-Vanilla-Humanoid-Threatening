package dev.kizuna.meridian.humanoid.fabric.mixin;

import dev.kizuna.meridian.humanoid.fabric.BirthVolumes;
import dev.kizuna.meridian.humanoid.fabric.HumanoidActivityReleases;
import dev.kizuna.meridian.humanoid.fabric.HumanoidBodyState;
import dev.kizuna.meridian.humanoid.fabric.HumanoidTechniqueHost;
import dev.kizuna.meridian.humanoid.fabric.HumanoidBirthPlan;
import dev.kizuna.meridian.humanoid.fabric.HumanoidEntityAccess;
import dev.kizuna.meridian.humanoid.fabric.HumanoidFabric;
import dev.kizuna.meridian.humanoid.fabric.HumanoidWitchHands;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.damagesource.DamageSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/** 将身体快照按实体保存；查询宿主前不创建身体。 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityHumanoidMixin implements HumanoidEntityAccess {
    @Unique private static final int meridian$MAX_SAVED_RECEIPTS = 32;
    @Unique private static final Logger meridian$LOGGER = LoggerFactory.getLogger("meridian_humanoid_host");
    @Unique private HumanoidBodyState meridian$body;
    @Unique private HumanoidBirthPlan meridian$birthPlan;
    @Unique private BirthVolumes meridian$birthVolumes;
    @Unique private boolean meridian$awaitingVolumeBirth = true;
    @Unique private static final String meridian$PENDING_VOLUMES = "meridian_humanoid_pending_volumes";
    @Unique private static final String meridian$BIRTH_KEY = "meridian_humanoid_birth";
    @Unique private byte[] meridian$savedBody;
    @Unique private byte[][] meridian$savedReceipts = new byte[0][];
    @Unique private String meridian$savedRegionSource = "";
    @Unique private CompoundTag meridian$savedRegionDebt;
    @Unique private UUID meridian$savedOwner;
    @Unique private boolean meridian$loading;
    @Unique private CompoundTag meridian$preservedBodyNbt;
    @Unique private boolean meridian$loadFailed;
    @Unique private boolean meridian$loadFailureLogged;
    @Unique private boolean meridian$releaseQueued;
    @Unique private boolean meridian$dimensionTransferred;
    @Unique private long meridian$loadedAtMillis = HumanoidEntityAccess.NO_LOAD_TIMESTAMP;

    @Override
    public boolean meridian$awaitingVolumeBirth() {
        return meridian$awaitingVolumeBirth;
    }

    @Override
    public void meridian$skipVolumeBirth() {
        meridian$awaitingVolumeBirth = false;
    }

    @Override
    public BirthVolumes meridian$birthVolumes() {
        return meridian$birthVolumes;
    }

    @Override
    public void meridian$birthVolumes(BirthVolumes volumes) {
        meridian$birthVolumes = volumes;
        meridian$awaitingVolumeBirth = false;
    }

    @Inject(method = "die", at = @At("HEAD"))
    private void meridian$restoreWitchHand(DamageSource source, CallbackInfo callback) {
        // 掉落计算前恢复原物，临时巫药不能替代原主手掉落。
        HumanoidTechniqueHost.dying((LivingEntity) (Object) this);
        HumanoidWitchHands.restore((LivingEntity) (Object) this);
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void meridian$saveWitchHand(ValueOutput output, CallbackInfo callback) {
        // 区块写盘先于卸载事件，显式保留正在借用的原主手。
        HumanoidWitchHands.save((LivingEntity) (Object) this, output);
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void meridian$loadWitchHand(ValueInput input, CallbackInfo callback) {
        // 原版装备读取后覆盖临时药瓶，旧施放由功法宿主恢复。
        HumanoidWitchHands.load((LivingEntity) (Object) this, input);
    }

    @Override
    public HumanoidBirthPlan meridian$birthPlan() {
        return meridian$birthPlan;
    }

    @Override
    public void meridian$birthPlan(HumanoidBirthPlan plan) {
        meridian$birthPlan = plan;
    }

    @Override
    public HumanoidBodyState meridian$humanoidBody() {
        // 身体状态随实体对象生命周期存在，不使用全局 UUID 表强引用卸载实体。
        if (meridian$body != null && !HumanoidFabric.isClaimed((LivingEntity) (Object) this)) {
            return null;
        }
        return meridian$body;
    }

    @Override
    public void meridian$humanoidBody(HumanoidBodyState state) {
        // 宿主完成快照校验后才发布实体级引用。
        meridian$body = state;
        if (state != null) {
            HumanoidActivityReleases.bind((LivingEntity) (Object) this, state);
        }
        meridian$dimensionTransferred = false;
        if (state != null && meridian$birthPlan != null && !meridian$birthPlan.recordsExplicitEggBirth()) {
            meridian$birthPlan = null;
        }
        meridian$preservedBodyNbt = null;
        meridian$savedBody = null;
        meridian$savedReceipts = new byte[0][];
        if (state == null) {
            meridian$savedRegionSource = "";
        } else {
            meridian$savedRegionSource = state.regionSource();
        }
        meridian$savedRegionDebt = null;
        meridian$savedOwner = ((Entity) (Object) this).getUUID();
    }

    @Override
    public byte[] meridian$humanoidSavedBody() {
        // 未绑定实体只返回读取 NBT 的原始快照，不能在此处触发创建。
        return meridian$savedBody;
    }

    @Override
    public byte[][] meridian$humanoidSavedReceipts() {
        // 逐条克隆回执，宿主修改返回数组时不会改变实体暂存数据。
        byte[][] copy = new byte[meridian$savedReceipts.length][];
        for (int index = 0; index < meridian$savedReceipts.length; index++) {
            byte[] source = meridian$savedReceipts[index];
            int length = source.length;
            byte[] receiptCopy = new byte[length];
            System.arraycopy(source, 0, receiptCopy, 0, length);
            copy[index] = receiptCopy;
        }
        return copy;
    }

    @Override
    public CompoundTag meridian$humanoidSavedRegionDebt() {
        // 欠账跟身体一起读进来，恢复身体时交给宿主；返回副本，宿主改不到暂存的标签。
        return meridian$savedRegionDebt == null ? null : meridian$savedRegionDebt.copy();
    }

    @Override
    public String meridian$humanoidSavedRegionSource() {
        // 区域来源是出生元数据，只读返回，不能由调试命令改写。
        return meridian$savedRegionSource;
    }

    @Override
    public UUID meridian$humanoidSavedOwner() {
        // 旧存档没有 owner_uuid 时由当前实体 UUID 补齐。
        if (meridian$savedOwner == null) {
            return ((Entity) (Object) this).getUUID();
        }
        return meridian$savedOwner;
    }

    @Override
    public boolean meridian$humanoidLoading() {
        // 保存加载期间禁止其他附属通过健康查询抢先创建一具新身体。
        return meridian$loading;
    }

    @Override
    public boolean meridian$humanoidLoadFailed() {
        // 坏身体标签只允许原样保存，健康宿主必须继续拒绝使用这具身体。
        return meridian$loadFailed;
    }

    @Override
    public boolean meridian$dimensionTransferred() {
        // 跨维度复制的身体沿用传送时刻，不能套用区块卸载暂停。
        return meridian$dimensionTransferred;
    }

    @Override
    public void meridian$markDimensionTransferred() {
        // restoreFrom 先标记目标，身体宿主绑定成功后会清除此运行态标记。
        meridian$dimensionTransferred = true;
    }

    @Override
    public long meridian$loadedAtMillis() {
        // 没有从实体载入事件取得边界时保留哨兵值。
        return meridian$loadedAtMillis;
    }

    @Override
    public void meridian$loadedAtMillis(long millis) {
        // 区块读档后记录在线恢复边界，首次健康查询可以补算加载后的时间。
        meridian$loadedAtMillis = millis;
    }

    @Override
    public void meridian$beginHumanoidLoading() {
        // NBT 读取完成前阻止其他附属提前创建身体。
        meridian$loading = true;
        meridian$loadFailed = false;
        meridian$preservedBodyNbt = null;
    }

    @Override
    public void meridian$finishHumanoidLoading() {
        // 在宿主真正绑定以前保留原标签，包括封存个体的旧字段和回执。
        meridian$loading = false;
    }

    @Override
    public boolean meridian$humanoidReleaseQueued() {
        // 移除重入时使用已入队事实阻止重复释放。
        return meridian$releaseQueued;
    }

    @Override
    public void meridian$markHumanoidReleaseQueued() {
        // 标记释放请求已归世界账本处理。
        meridian$releaseQueued = true;
    }

    @Override
    public void meridian$writeHumanoidNbt(CompoundTag nbt) {
        // 已创建身体写回最新快照；未创建身体保留原始字节，跨区块卸载不重抽。
        if (meridian$preservedBodyNbt != null) {
            // 读取尚未完成或已经失败时保留原标签，不能让坏身体阻断整个实体保存。
            nbt.put("meridian_humanoid", meridian$preservedBodyNbt.copy());
            return;
        }
        if (meridian$body == null && (meridian$savedBody == null || meridian$savedBody.length == 0)) {
            return;
        }
        byte[] body;
        byte[][] receipts;
        UUID ownerId;
        String regionSource;
        CompoundTag regionDebt;
        if (meridian$body == null) {
            body = meridian$savedBody;
            receipts = meridian$savedReceipts;
            ownerId = meridian$humanoidSavedOwner();
            regionSource = meridian$savedRegionSource;
            regionDebt = meridian$savedRegionDebt;
        } else {
            HumanoidTechniqueHost.settleGuardIfNeeded((LivingEntity) (Object) this, meridian$body);
            body = meridian$body.encodeBody();
            receipts = meridian$body.encodeReceipts();
            ownerId = ((Entity) (Object) this).getUUID();
            regionSource = meridian$body.regionSource();
            regionDebt = meridian$body.regionDebtTag();
        }
        CompoundTag stored = new CompoundTag();
        stored.putByteArray("body", body);
        stored.store("owner_uuid", UUIDUtil.CODEC, ownerId);
        stored.putString("region_source", regionSource);
        if (regionDebt != null) {
            stored.put("region_debt", regionDebt.copy());
        }
        if (meridian$birthVolumes != null) {
            stored.put("volume_grant", meridian$birthVolumes.save());
        }
        ListTag receiptList = new ListTag();
        for (byte[] receipt : receipts) {
            receiptList.add(new ByteArrayTag(receipt));
        }
        stored.put("receipts", receiptList);
        nbt.put("meridian_humanoid", stored);
    }

    @Inject(method = "readAdditionalSaveData", at = @At("HEAD"))
    private void meridian$beginRead(ValueInput input, CallbackInfo callback) {
        // 先保留独立的原始标签，校验失败只隔离身体功能，不能中断整个实体读档。
        meridian$beginHumanoidLoading();
        // 26.2 实体存档经 ValueInput 读取；身体仍整体读成复合标签，字段校验沿用标签写法。
        Optional<CompoundTag> saved = input.read("meridian_humanoid", CompoundTag.CODEC);
        meridian$birthPlan = meridian$readBirthPlan(input);
        if (saved.isEmpty()) {
            if (input.getBooleanOr(meridian$PENDING_VOLUMES, false /* fallback */)) {
                meridian$awaitingVolumeBirth = true;
            }
            return;
        }
        if (meridian$birthPlan != null && !meridian$birthPlan.recordsExplicitEggBirth()) {
            meridian$birthPlan = null;
        }
        CompoundTag stored = saved.get();
        meridian$preservedBodyNbt = stored.copy();
        try {
            meridian$readBody(stored);
        } catch (RuntimeException failure) {
            meridian$loadFailed = true;
            meridian$body = null;
            if (!meridian$loadFailureLogged) {
                meridian$loadFailureLogged = true;
                Entity entity = (Entity) (Object) this;
                meridian$LOGGER.error("类人实体身体 NBT 加载失败，保留原始数据 subject={}",
                        entity.getStringUUID(), failure);
            }
        }
    }

    @Unique
    private HumanoidBirthPlan meridian$readBirthPlan(ValueInput input) {
        try {
            return input.read(meridian$BIRTH_KEY, CompoundTag.CODEC).map(HumanoidBirthPlan::load).orElse(null);
        } catch (IllegalArgumentException | NoSuchElementException invalid) {
            meridian$LOGGER.warn("实体出生事实无效，按未知来源建身 subject={}",
                    ((Entity) (Object) this).getStringUUID(), invalid);
            return null;
        }
    }

    @Unique
    private void meridian$readBody(CompoundTag stored) {
        // 身体字段完整通过校验后才更新缓存，不能将坏回执当成合法空窗口。
        if (!meridian$hasTag(stored, "body", Tag.TAG_BYTE_ARRAY)
                || !meridian$hasTag(stored, "receipts", Tag.TAG_LIST)) {
            throw new IllegalArgumentException("类人实体身体 NBT 字段缺失");
        }
        byte[] savedBody = stored.getByteArray("body").orElseThrow();
        if (savedBody.length == 0) {
            throw new IllegalArgumentException("类人实体身体快照不能为空");
        }
        byte[][] savedReceipts = meridian$readReceipts(stored);
        UUID savedOwner = meridian$readOwner(stored);
        CompoundTag savedDebt = null;
        if (stored.contains("region_debt")) {
            // 先按欠账规则校验一遍，坏字段和坏身体一样让读档失败，不当作「不欠」。
            savedDebt = stored.getCompound("region_debt").orElseThrow(
                    () -> new IllegalArgumentException("类人实体欠账字段类型无效"));
            HumanoidBodyState.validateRegionDebt(savedDebt);
        }
        BirthVolumes savedGrant = null;
        if (stored.contains("volume_grant")) {
            savedGrant = BirthVolumes.load(stored.getCompound("volume_grant").orElseThrow());
        }

        // 所有必需字段通过校验后才更新实体缓存，坏档不能留下半恢复状态。
        meridian$awaitingVolumeBirth = false;
        meridian$birthVolumes = savedGrant;
        meridian$body = null;
        meridian$savedBody = savedBody;
        meridian$savedReceipts = savedReceipts;
        meridian$savedOwner = savedOwner;
        if (meridian$hasTag(stored, "region_source", Tag.TAG_STRING)) {
            meridian$savedRegionSource = stored.getString("region_source").orElseThrow();
        } else {
            meridian$savedRegionSource = "";
        }
        meridian$savedRegionDebt = savedDebt;
    }

    @Unique
    private byte[][] meridian$readReceipts(CompoundTag stored) {
        // 原始列表保留真实元素类型，不能把错误类型吞成空回执窗口；26.2 的列表可混放类型，逐个元素检查。
        ListTag receiptList = (ListTag) stored.get("receipts");
        int receiptCount = receiptList.size();
        if (receiptCount > meridian$MAX_SAVED_RECEIPTS) {
            throw new IllegalArgumentException("类人实体身体回执列表无效");
        }
        byte[][] receipts = new byte[receiptCount][];
        for (int index = 0; index < receiptCount; index++) {
            if (!(receiptList.get(index) instanceof ByteArrayTag receipt)) {
                throw new IllegalArgumentException("类人实体身体回执列表无效");
            }
            receipts[index] = receipt.getAsByteArray();
        }
        return receipts;
    }

    @Unique
    private UUID meridian$readOwner(CompoundTag stored) {
        // 旧存档缺少 owner_uuid 时补当前实体 UUID，错误类型仍拒绝恢复。
        boolean uuidPresent = meridian$hasTag(stored, "owner_uuid", Tag.TAG_INT_ARRAY);
        if (stored.contains("owner_uuid") && !uuidPresent) {
            throw new IllegalArgumentException("类人实体身体 owner_uuid 类型无效");
        }
        if (uuidPresent) {
            // 与旧版读取一致，只接受恰好四个整数的数组。
            return stored.read("owner_uuid", UUIDUtil.CODEC)
                    .orElseThrow(() -> new IllegalArgumentException("类人实体身体 owner_uuid 类型无效"));
        }
        return ((Entity) (Object) this).getUUID();
    }

    @Unique
    private static boolean meridian$hasTag(CompoundTag stored, String key, byte type) {
        // 26.2 按名取值会跨数值类型转换，先核对原始标签类型，坏档才不会被当作合法字段。
        Tag value = stored.get(key);
        return value != null && value.getId() == type;
    }

    @Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
    private void meridian$finishRead(ValueInput input, CallbackInfo callback) {
        // 未创建实体保持缓存状态；健康宿主会在主线程按实体类型验证后恢复。
        meridian$finishHumanoidLoading();
    }

    @Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
    private void meridian$writeBody(ValueOutput output, CallbackInfo callback) {
        // 快照与回执同属实体复合标签，确保区块卸载不会只保存一半身体。
        // 26.2 实体存档经 ValueOutput 写入；先组成与旧版相同的复合标签，再整体存入同一个键。
        CompoundTag holder = new CompoundTag();
        if (meridian$awaitingVolumeBirth && meridian$body == null && meridian$savedBody == null) {
            LivingEntity entity = (LivingEntity) (Object) this;
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
            var species = HumanoidSpecies.fromEntityId(id);
            if (species.filter(entry -> BirthVolumes.supports(entity, entry)).isPresent()) {
                output.putBoolean(meridian$PENDING_VOLUMES, true /* awaitingBirth */);
            }
        }
        if (meridian$birthPlan != null) {
            output.store(meridian$BIRTH_KEY, CompoundTag.CODEC, meridian$birthPlan.save());
        }
        HumanoidFabric.beforeEntitySave((LivingEntity) (Object) this);
        meridian$writeHumanoidNbt(holder);
        holder.getCompound("meridian_humanoid")
                .ifPresent(stored -> output.store("meridian_humanoid", CompoundTag.CODEC, stored));
    }
}
