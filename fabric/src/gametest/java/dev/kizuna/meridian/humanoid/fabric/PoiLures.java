package dev.kizuna.meridian.humanoid.fabric;

import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.check;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;

/** 路边摆一只没人占的木桶、一张床、一口钟：原版村民见了就要认的三样。 */
record PoiLures(ServerLevel level, BlockPos barrel, BlockPos bed, BlockPos bell) {
    /** 从早上开始的环境：原版村民只在上工、闲逛的时辰去占看上的工位，傍晚聚会和夜里都不去；整仓跑到哪个时辰不一定。 */
    static final String DAYTIME = "meridian_humanoid_test:poi_daytime";

    private static final List<MemoryModuleType<GlobalPos>> CLAIMS = List.of(MemoryModuleType.HOME,
            MemoryModuleType.JOB_SITE, MemoryModuleType.POTENTIAL_JOB_SITE, MemoryModuleType.MEETING_POINT);

    /** 三样从 {@code column} 起往东一字排开，各隔一格；{@code bed} 是床头。 */
    static PoiLures place(GameTestHelper context, BlockPos column) {
        ServerLevel level = context.getLevel();
        BlockPos barrel = HumanoidTravels.ground(level, column).orElseThrow();
        BlockPos bell = HumanoidTravels.ground(level, column.east(2)).orElseThrow();
        BlockPos foot = HumanoidTravels.ground(level, column.east(4)).orElseThrow();
        level.setBlockAndUpdate(barrel, Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(bell, Blocks.BELL.defaultBlockState());
        var bed = Blocks.BED.red().defaultBlockState().setValue(BedBlock.FACING, Direction.EAST);
        level.setBlock(foot, bed.setValue(BedBlock.PART, BedPart.FOOT), Block.UPDATE_CLIENTS);
        level.setBlock(foot.east(), bed.setValue(BedBlock.PART, BedPart.HEAD), Block.UPDATE_CLIENTS);
        PoiLures lures = new PoiLures(level, barrel, foot.east(), bell);
        check(context, lures.count(PoiManager.Occupancy.HAS_SPACE) == 3 && lures.count(PoiManager.Occupancy.IS_OCCUPIED) == 0,
                "前提不成立：木桶、床、钟没有都空着等人认");
        return lures;
    }

    /** 三样里有几样还有名额、或者有几样被人占着。 */
    long count(PoiManager.Occupancy occupancy) {
        return level.getPoiManager().getInSquare(type -> true, bell, 8, occupancy)
                .filter(found -> List.of(barrel, bed, bell).contains(found.getPos())).count();
    }

    /** 他认了什么；什么都没认是空串。 */
    String claimed(Mob mob) {
        StringBuilder found = new StringBuilder();
        for (var memory : CLAIMS) {
            mob.getBrain().getMemory(memory).ifPresent(at ->
                    found.append("记着 ").append(memory).append(" 在 ").append(at.pos().toShortString()).append("；"));
        }
        long taken = count(PoiManager.Occupancy.IS_OCCUPIED);
        return taken == 0 ? found.toString() : found.append("被占 ").append(taken).append(" 样").toString();
    }

    /** 家、集合处都认了，工位也看上或认下了。 */
    boolean claimedAll(Mob mob) {
        var brain = mob.getBrain();
        return brain.hasMemoryValue(MemoryModuleType.HOME) && brain.hasMemoryValue(MemoryModuleType.MEETING_POINT)
                && (brain.hasMemoryValue(MemoryModuleType.JOB_SITE) || brain.hasMemoryValue(MemoryModuleType.POTENTIAL_JOB_SITE));
    }

    /** 替他占下一处，记进他脑子里：和原版认领做的是同两件事。 */
    static void own(ServerLevel level, Mob mob, MemoryModuleType<GlobalPos> memory, BlockPos at) {
        level.getPoiManager().take(type -> true, (type, pos) -> pos.equals(at), at, 1).orElseThrow();
        mob.getBrain().setMemory(memory, GlobalPos.of(level.dimension(), at));
    }

    /** 原版正领着他往这一处看（占工位那件事在跑）。 */
    static boolean drawnTo(Mob mob, BlockPos at) {
        return mob.getBrain().getMemory(MemoryModuleType.LOOK_TARGET)
                .filter(look -> look.currentBlockPosition().equals(at)).isPresent();
    }

    void clear() {
        for (BlockPos pos : List.of(barrel, bell, bed, bed.west())) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        }
    }
}
