package dev.kizuna.meridian.humanoid.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.meridian.human.fabric.BasicBreathingGrant;
import dev.kizuna.meridian.human.fabric.HumanRevivalLines;
import dev.kizuna.meridian.humanoid.server.OriginVolumes;
import dev.kizuna.meridian.origin.fabric.OriginEntrypoint;
import dev.kizuna.meridian.origin.fabric.OriginRegistrar;
import dev.kizuna.meridian.origin.fabric.OriginTalentType;
import dev.kizuna.meridian.origin.fabric.OriginThreatType;
import dev.kizuna.meridian.origin.fabric.Origins;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.TechniqueLearned;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Unit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 出身附属的登记入口：一次性天赋 {@code meridian_humanoid:starting_volume}（选定出身时学会一卷功法），
 * 常驻天赋 {@code meridian_humanoid:villager_standing}（每个村民对这名玩家的声望多出一截，买卖跟着便宜），
 * 威胁 {@code meridian_humanoid:ill_repute}（恶名：声望低一截，列在出身卡的「麻烦」里，和天赋那条相加）。
 * 开局卷放在这里而不放功法库：出身附属要 Human 或本附属的身体宿主才能初始化，功法库自己的测试装配里没有。
 */
public final class OriginTalents implements OriginEntrypoint {
    /** 声望天赋的上下限：原版闲话声望到 -100 铁傀儡就动手，出身不该一笔把人推到那一步。 */
    static final int MAX_REPUTATION = 100;
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/origin");
    static final Codec<StartingVolume> VOLUME = RecordCodecBuilder.create(instance -> instance.group(
            Codec.STRING.fieldOf("volume").forGetter(StartingVolume::volume))
            .apply(instance, StartingVolume::new));
    private static final Codec<Integer> REPUTATION = Codec.intRange(-MAX_REPUTATION, MAX_REPUTATION);
    static final Codec<VillagerStanding> STANDING = RecordCodecBuilder.create(instance -> instance.group(
            REPUTATION.fieldOf("reputation").forGetter(VillagerStanding::reputation))
            .apply(instance, VillagerStanding::new));
    /** 开局卷这一类。 */
    public static final OriginTalentType<StartingVolume> STARTING_VOLUME = OriginTalentType.oneShot(
            Identifier.parse("meridian_humanoid:starting_volume"), VOLUME, OriginTalents::learn);
    /** 村民声望这一类。 */
    public static final OriginTalentType<VillagerStanding> VILLAGER_STANDING = OriginTalentType.standing(
            Identifier.parse("meridian_humanoid:villager_standing"), STANDING);
    /** 恶名只往下扣：要加声望写天赋那条。 */
    static final Codec<VillagerStanding> ILL_REPUTE_PARAMS = RecordCodecBuilder.create(instance -> instance.group(
            Codec.intRange(-MAX_REPUTATION, 0).fieldOf("reputation").forGetter(VillagerStanding::reputation))
            .apply(instance, VillagerStanding::new));
    /** 恶名这一类：重生开局声望低（用户 12-04「声望低开局」，12-05 勾定 −20）。 */
    public static final OriginThreatType<VillagerStanding> ILL_REPUTE = new OriginThreatType<>(
            Identifier.parse("meridian_humanoid:ill_repute"), ILL_REPUTE_PARAMS);
    static final Identifier REBORN = Identifier.parse("meridian_humanoid:reborn");
    static final String REVIVAL_LINE = "meridian_humanoid.revival.weak.reborn.";
    private static final OriginTalentType<Unit> BASIC_BREATHING = OriginTalentType.standing(
            Identifier.parse("meridian_humanoid:basic_breathing"), MapCodec.unit(Unit.INSTANCE).codec());

    @Override
    public void register(OriginRegistrar registrar) {
        // 出身附属读数据包前收齐各附属的类型。
        registrar.talent(STARTING_VOLUME);
        registrar.talent(VILLAGER_STANDING);
        registrar.talent(BASIC_BREATHING);
        registrar.threat(ILL_REPUTE);
    }

    static void initialize() {
        // 开服在第一个 tick 核对（和学卷表一起）；/reload 出身附属重读完再核对一次，不对只记错误，出身已经换成新的了。
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register(CrisisFabric.AFTER_ORIGINS,
                (server, resources, success) -> {
                    if (success) {
                        reloaded(server);
                    }
                });
        Origins.CHOSEN.register((player, origin) -> refreshBreathing(player));
        Origins.READY.register((player, origin) -> refreshBreathing(player));
        // 重生归来复活时可以抽到的三句专属虚弱提示（用户 12-04 定），和 Human 的通用句混在一起抽。
        HumanRevivalLines.register(player -> Origins.chosen(player).filter(origin -> origin.id().equals(REBORN)).isPresent(),
                List.of(REVIVAL_LINE + 1, REVIVAL_LINE + 2, REVIVAL_LINE + 3));
    }

    private static void refreshBreathing(ServerPlayer player) {
        // 常驻授权只认当前出身，已经学到的卷在改换出身后仍属于玩家。
        var grant = Origins.talents(player, BASIC_BREATHING).isEmpty()
                ? BasicBreathingGrant.ABSENT : BasicBreathingGrant.PRESENT;
        BasicBreathingGrant.CHANGED.invoker().refresh(player, grant);
    }

    private static void reloaded(MinecraftServer server) {
        // 出身数据已经换成新定义，在线玩家的常驻授权也要更新。
        server.getPlayerList().getPlayers().forEach(OriginTalents::refreshBreathing);
        try {
            requireVolumes();
        } catch (RuntimeException invalid) {
            LOGGER.error("重载后的出身开局卷不对，选了这些出身的玩家学不到：{}", invalid.getMessage(), invalid);
        }
    }

    static void requireVolumes() {
        // 每个出身的开局卷都要已装、前置卷写在前面；没有开局卷的出身也列上，核对时跳过。
        var registry = TechniqueFabric.service().registry();
        Map<String, List<String>> volumes = new LinkedHashMap<>();
        Origins.all().forEach((id, origin) -> volumes.put(id.toString(),
                origin.talents(STARTING_VOLUME).stream().map(StartingVolume::volume).toList()));
        OriginVolumes.require(volumes, volume -> registry.findVolume(volume).isPresent(),
                volume -> registry.findVolume(volume).orElseThrow().getPrerequisiteVolumeIdsList());
    }

    static void learn(ServerPlayer player, StartingVolume params) {
        // 走功法服务的正式学卷，已经会了就不变；身体宿主不在、前置卷没会时抛，出身附属下次进服再发。
        // 学会以后和读卷轴一样收尾：第一次学卷讲槽位用法、推研习横幅、触发功法谱进度（走查 D8）。
        TechniqueFabric.service().learn(player.getUUID(), params.volume());
        TechniqueLearned.announce(player, params.volume());
    }

    /** 出身给这名玩家的村民声望：天赋和恶名几条相加；没选出身是 0。读的是出身附属的内存缓存。 */
    public static int reputation(ServerPlayer player) {
        return Origins.talents(player, VILLAGER_STANDING).stream().mapToInt(VillagerStanding::reputation).sum()
                + Origins.threats(player, ILL_REPUTE).stream().mapToInt(VillagerStanding::reputation).sum();
    }

    /** 出身 JSON 里开局卷这一条的参数：一卷功法的完整 ID。 */
    public record StartingVolume(String volume) {
        // 只有卷 ID，装没装开服时核对。
    }

    /** 出身 JSON 里声望（天赋）或恶名（威胁）这一条的参数：加在原版闲话声望上的数。 */
    public record VillagerStanding(int reputation) {
        // 只有一个数，可正可负。
    }
}
