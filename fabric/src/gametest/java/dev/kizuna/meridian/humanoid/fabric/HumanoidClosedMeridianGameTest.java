package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.CrisisParty;
import dev.kizuna.meridian.humanoid.server.HumanoidBrainConfig;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.humanoid.server.VolumePool;
import dev.kizuna.meridian.humanoid.server.VolumeTable;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.server.TechniqueState;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;

/**
 * 学卷表抽中了经脉不够学的卷：跳过这一卷和靠它当前置的后续卷，别的卷照学，人照样入场。
 * 没修之前异常从 prepare 冒出去，刷人走的是服务器 tick，会直接崩服。
 */
public final class HumanoidClosedMeridianGameTest {
    /** 要一条木经：生人从不开木经。 */
    private static final String WOOD = "meridian_humanoid_test:wood_volume";
    /** 自己只要金经，但前置是木经卷。 */
    private static final String WOOD_NEXT = "meridian_humanoid_test:wood_next";
    /** 要一条金经：真炁档必开。 */
    private static final String METAL = "meridian_humanoid_test:metal_volume";
    /** 不要经脉。 */
    private static final String PLAIN = "meridian_humanoid_test:plain_volume";

    @GameTest
    public void volumeNeedingAClosedMeridianIsSkippedWithItsFollowUp(GameTestHelper context) {
        var original = HumanoidBrain.config();
        HumanoidBrain.configure(certain(original, List.of(WOOD, WOOD_NEXT, METAL)));
        Mob mob = null;
        try {
            mob = spawn(context);
            context.assertFalse(knows(mob, WOOD), "没开木经却学会了木经卷");
            context.assertFalse(knows(mob, WOOD_NEXT), "缺了前置却学会了后续卷");
            context.assertTrue(knows(mob, METAL), "排在后面、学得了的卷没学");
            // 再绑定一次不重学、不抛：学卷只分一次。
            context.assertTrue(knows(mob, METAL), "再次准备会话丢了已学的卷");
        } finally {
            HumanoidBrain.configure(original);
            if (mob != null) {
                mob.discard();
            }
        }
        context.succeed();
    }

    @GameTest
    public void crisisLeaderSkipsRememberedVolumesItCannotLearn(GameTestHelper context) {
        // 危机头目配卷：记仇记着的木经后续卷（连同前置）学不了就跳过，学得了的金经仇家卷照学。
        var original = HumanoidBrain.config();
        HumanoidBrain.configure(certain(original, List.of()));
        Mob leader = null;
        try {
            leader = spawn(context);
            var member = new CrisisParty.Member(HumanoidSpecies.VINDICATOR.entityId(), HumanoidTier.TRUE_QI,
                    false /* elite */);
            CrisisArrivals.teach(leader, member, Optional.of(METAL), List.of(WOOD_NEXT));
            context.assertFalse(knows(leader, WOOD), "头目没开木经却学会了木经卷");
            context.assertFalse(knows(leader, WOOD_NEXT), "头目缺了前置却学会了后续卷");
            context.assertTrue(knows(leader, METAL), "头目没学会学得了的仇家卷");
        } finally {
            HumanoidBrain.configure(original);
            if (leader != null) {
                leader.discard();
            }
        }
        context.succeed();
    }

    @GameTest
    public void poolRejectsVolumesThatNeedAnOpenMeridian(GameTestHelper context) {
        // 出生卷池的卷抽中就整卷必学：要开经脉的卷放进去，入门、进阶两个位置都要在开服核对时报错，并点出是哪一卷哪一式。
        var registry = TechniqueFabric.service().registry();
        var shipped = HumanoidBrain.config().volumePool();
        context.assertFalse(shipped.books().isEmpty(), "随包的卷池是空的，这条测试没有核到东西");
        BirthVolumes.validate(shipped, registry);
        BirthVolumes.validate(pool(PLAIN, Optional.empty()), registry);
        for (var pool : List.of(pool(METAL, Optional.empty()), pool(PLAIN, Optional.of(METAL)))) {
            try {
                BirthVolumes.validate(pool, registry);
            } catch (IllegalArgumentException refused) {
                context.assertTrue(refused.getMessage().contains(METAL + " 的 meridian_humanoid_test:metal_jab"),
                        "报错没点出是哪一卷哪一式：" + refused.getMessage());
                continue;
            }
            context.fail("要开经脉的卷放进卷池，开服核对没有报错：" + pool.books());
        }
        context.succeed();
    }

    private static VolumePool pool(String upper, Optional<String> middle) {
        var book = new VolumePool.Book("meridian_humanoid_test:channel_book",
                HumanoidSpecies.VINDICATOR.entityId(), 1, List.of(upper), middle);
        return new VolumePool(1, 1, 1, List.of(book));
    }

    private static Mob spawn(GameTestHelper context) {
        return HumanoidSpawns.event(context.getLevel(), HumanoidSpecies.VINDICATOR,
                born -> HumanoidSpeciesBirths.birth(born, HumanoidTier.TRUE_QI),
                Vec3.atBottomCenterOf(context.absolutePos(BlockPos.ZERO)));
    }

    private static HumanoidBrainConfig certain(HumanoidBrainConfig original, List<String> volumes) {
        // 只换卫道士真炁档：三卷都必抽，前置排在前面。
        var species = new HashMap<>(original.volumes().species());
        var tiers = new EnumMap<HumanoidTier, List<VolumeTable.Grant>>(HumanoidTier.class);
        tiers.putAll(species.getOrDefault(HumanoidSpecies.VINDICATOR.entityId(), Map.of()));
        tiers.put(HumanoidTier.TRUE_QI, volumes.stream().map(id -> new VolumeTable.Grant(id, 1)).toList());
        species.put(HumanoidSpecies.VINDICATOR.entityId(), tiers);
        return original.withVolumes(new VolumeTable(species));
    }

    private static boolean knows(Mob mob, String volume) {
        var body = HumanoidTechniqueHost.prepare(mob).body().currentBody();
        var known = TechniqueState.read(body).getKnownList().stream().map(entry -> entry.getTechnique()).toList();
        return known.containsAll(TechniqueFabric.service().registry().findVolume(volume).orElseThrow()
                .getTechniquesList());
    }
}
