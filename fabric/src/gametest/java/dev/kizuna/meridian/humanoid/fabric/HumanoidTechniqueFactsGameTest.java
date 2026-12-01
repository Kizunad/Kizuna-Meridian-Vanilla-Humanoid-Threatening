package dev.kizuna.meridian.humanoid.fabric;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.phys.Vec3;

/**
 * 采集功法宿主事实不许载区块。区块卸载时原版在 DistanceManager.runAllUpdates 里逐个降级区块、发实体卸载回调；
 * 功法框架在卸载回调里收掉出招中的施放，会重新采集一次宿主事实。若这时读脚下方块，原版判这个降级中的区块不在，
 * 同步再跑一遍 runAllUpdates，外层的迭代被清空，整个服务器崩在 ReferenceOpenHashSet 上。
 * 这里用一个远处、没有票的区块代替「降级中」：两者对 hasChunk 都是假，读方块都会走同步载入。
 */
public final class HumanoidTechniqueFactsGameTest {
    /** 离测试结构足够远，测试服不会有票压着这里。 */
    private static final int FAR = 20_000;

    @GameTest
    public void inspectingFactsNeverLoadsTheChunk(GameTestHelper test) {
        var level = test.getLevel();
        var at = test.absolutePos(BlockPos.ZERO).offset(FAR, 0, FAR);
        int chunkX = SectionPos.blockToSectionCoord(at.getX());
        int chunkZ = SectionPos.blockToSectionCoord(at.getZ());
        test.assertTrue(!level.hasChunk(chunkX, chunkZ), "远处区块本来就是就绪的，这一测不成立");
        var mob = EntityTypes.VINDICATOR.create(level, EntitySpawnReason.COMMAND);
        mob.setPos(Vec3.atBottomCenterOf(at));
        var facts = HumanoidTechniqueFacts.inspect(mob);
        test.assertTrue(!level.hasChunk(chunkX, chunkZ), "采集功法事实时把不就绪的区块同步载了进来");
        test.assertTrue(!facts.getClimbing(), "区块不就绪却报了在攀爬");
        mob.discard();
        test.succeed();
    }
}
