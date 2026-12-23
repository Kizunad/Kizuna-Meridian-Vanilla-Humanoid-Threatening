package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.core.Anatomy;
import dev.kizuna.meridian.core.AnatomyState;
import dev.kizuna.meridian.core.BodySnapshot;
import dev.kizuna.meridian.human.server.HumanTrainingRules;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** 人体模板 NPC 的原版近战：肌肉做功带训练标记经类人健康宿主提交，命中照常，手臂记上训练负荷。 */
public final class HumanoidMeleeTrainingGameTest {
    private static final int TIMEOUT = 200;
    private static final int FLOOR_EDGE = 4;
    private static final BlockPos SUBJECT = new BlockPos(1, 1, 1);
    private static final BlockPos TARGET = new BlockPos(2, 1, 1);
    private static final double TARGET_HP = 200;
    private static final String TRAINED_ARM_SUFFIX = "_biceps_brachii";

    @GameTest(maxTicks = TIMEOUT)
    public void vindicatorMeleeHitsAndRecordsTrainingLoad(GameTestHelper context) {
        Vindicator subject = subject(context);
        Mob target = target(context);
        BodySnapshot before = body(subject);
        context.assertTrue(BodyProtobuf.fromTraining(HumanTrainingRules.configured().training())
                        .equals(arm(before).training()),
                "NPC 身体的训练定义与当前配置不一致");
        context.assertTrue(subject.doHurtTarget(context.getLevel(), target), "NPC 近战没有命中");
        BodySnapshot after = body(subject);
        double load = after.tissueStates().stream()
                .filter(state -> state.id().value().endsWith(TRAINED_ARM_SUFFIX))
                .mapToDouble(AnatomyState.Tissue::pendingTrainingLoad)
                .sum();
        context.assertTrue(load > 0, "NPC 近战没给手臂记训练负荷");
        context.assertTrue(after.revision() > before.revision(), "NPC 近战没提交肌肉做功");
        subject.discard();
        target.discard();
        context.succeed();
    }

    private static Vindicator subject(GameTestHelper context) {
        // 出生走正式内容入口，固定手持斧，关闭 AI 避免自行走动。
        for (int x = 0; x <= FLOOR_EDGE; x++) {
            for (int z = 0; z <= FLOOR_EDGE; z++) {
                context.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
        }
        Vindicator mob = EntityTypes.VINDICATOR.create(context.getLevel(), EntitySpawnReason.COMMAND);
        mob.setPos(Vec3.atBottomCenterOf(context.absolutePos(SUBJECT)));
        mob.setNoAi(true /* noAi */);
        mob.setPersistenceRequired();
        HumanoidSpeciesBirths.birth(mob, HumanoidTier.MORTAL);
        context.getLevel().addFreshEntity(mob);
        mob.setLeftHanded(false /* leftHanded */);
        mob.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.IRON_AXE));
        return mob;
    }

    private static Mob target(GameTestHelper context) {
        // 高血量牛只承受打击，不引入另一具身体或反击。
        Mob target = context.spawn(EntityTypes.COW, TARGET);
        target.setNoAi(true /* noAi */);
        target.getAttribute(Attributes.MAX_HEALTH).setBaseValue(TARGET_HP);
        target.setHealth((float) TARGET_HP);
        return target;
    }

    private static BodySnapshot body(Mob mob) {
        return ((HumanoidEntityAccess) mob).meridian$humanoidBody().currentBody();
    }

    private static Anatomy.TissueDefinition arm(BodySnapshot body) {
        return body.structure().tissues().stream()
                .filter(tissue -> tissue.id().value().endsWith(TRAINED_ARM_SUFFIX))
                .findFirst().orElseThrow();
    }
}
