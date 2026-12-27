package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.pb.BodyMessages.Realm;
import dev.kizuna.meridian.humanoid.server.VolumeTable;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.TechniqueVolumeSources;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.VolumeKnower;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.VolumeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Function;
import net.minecraft.resources.Identifier;

/** 把学卷表登记成功法谱的来源暗示：哪种类人到哪一档会哪一卷、多少比例会。 */
final class HumanoidVolumeSources {
    static final Identifier ID = Identifier.fromNamespaceAndPath("meridian_humanoid_host", "volume_table");

    private HumanoidVolumeSources() {
        // 只有静态入口。
    }

    static void register() {
        // 学卷表在初始化期已加载；每次汇总都读当前那份，换表后调 TechniqueVolumeSources.refresh 即可。
        TechniqueVolumeSources.register(ID, server ->
                sources(HumanoidBrain.config().volumes(), HumanoidVolumeSources::prerequisites));
    }

    static List<String> prerequisites(String volume) {
        // 目录里没有的卷当作没有前置，由功法谱汇总时照原来的话报「卷不在功法目录里」。
        return TechniqueFabric.service().registry().findVolume(volume)
                .map(found -> List.copyOf(found.getPrerequisiteVolumeIdsList())).orElse(List.of());
    }

    static List<VolumeSource> sources(VolumeTable table, Function<String, List<String>> prerequisites) {
        // 物种按 ID 排序、档位按游炁到真炁，表内卷序不变；凡人档没有境界可说，没有人会的卷不会出现，都不登记。
        var sources = new ArrayList<VolumeSource>();
        new TreeMap<>(table.species()).forEach((entityId, tiers) -> {
            for (HumanoidTier tier : List.of(HumanoidTier.WANDERING_QI, HumanoidTier.TRUE_QI)) {
                for (VolumeTable.Grant grant : tiers.getOrDefault(tier, List.of())) {
                    double share = table.share(entityId, tier, grant.volume(), prerequisites);
                    if (share > 0) {
                        sources.add(source(entityId, tier, grant.volume(), share));
                    }
                }
            }
        });
        return List.copyOf(sources);
    }

    private static VolumeSource source(String entityId, HumanoidTier tier, String volume, double share) {
        // 档位换成协议里的境界（同名枚举），占比是这一档里真会这卷的比例。
        var knower = VolumeKnower.newBuilder()
                .setEntityType(entityId)
                .setRealm(Realm.valueOf(tier.variant().realm().name()))
                .setShare(share);
        return VolumeSource.newBuilder().setVolumeId(volume).setKnower(knower).build();
    }
}
