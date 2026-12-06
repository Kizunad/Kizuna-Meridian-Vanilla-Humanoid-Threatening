package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages.MeridianOpeningStage;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.KnownTechnique;
import dev.kizuna.meridian.technique.server.TechniqueSelector;
import java.util.Optional;
import java.util.Random;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;

/**
 * 天生式不存进功法进度（功法库按身体当场算），大脑读候选时要补上：身体条件满足的补进来、能被选中；
 * 条件不满足的不补。两式只绑物种夹具的测试图纸，见 innate_catalog.txtpb。
 */
public final class HumanoidInnateGameTest {
    private static final int SPAWN = 2;
    private static final int TARGET_Z = SPAWN + 2;
    private static final String JAB = "meridian_humanoid_test:innate_jab";
    private static final String LOCKED = "meridian_humanoid_test:locked_jab";
    private static final String LAYER_TAG = "human:layer_wandering_qi";

    @GameTest
    public void brainSelectsAnUnlockedInnateForm(GameTestHelper test) {
        var goat = goat(test);
        var cow = test.spawn(EntityTypes.COW, SPAWN, SPAWN, TARGET_Z);
        cow.setNoAi(true /* aiDisabled */);
        try {
            var readout = read(goat, Optional.of(new HumanoidOpponent(cow, Optional.empty())));
            var jab = readout.known().stream().filter(known -> known.getTechnique().getId().equals(JAB)).findFirst();
            test.assertTrue(jab.isPresent(), "天生式没补进会的式：" + readout.known());
            test.assertTrue(jab.orElseThrow().getSource().equals(HumanoidRepertoires.INNATE_SOURCE),
                    "补进来的天生式来源不对：" + jab.orElseThrow().getSource());
            test.assertTrue(TechniqueSelector.castable(readout.context(), jab.orElseThrow(),
                            dev.kizuna.meridian.technique.fabric.TechniqueFabric.service().registry()
                                    .find(jab.orElseThrow().getTechnique()).orElseThrow()),
                    "天生式补进来了却放不了");
            test.assertTrue(readout.repertoire().strikes().stream().anyMatch(strike -> strike.technique().equals(JAB)),
                    "天生式没进大脑的打击候选：" + readout.repertoire().strikes());
            var chosen = TechniqueSelector.choose(readout.context(), readout.strikes(), new Random(1));
            test.assertTrue(chosen.map(reference -> reference.getId().equals(JAB)).orElse(false),
                    "对手在身前，大脑没选天生式：" + chosen);
        } finally {
            HumanoidTechniqueHost.removed(goat);
            goat.discard();
            cow.discard();
        }
        test.succeed();
    }

    @GameTest
    public void innateFormWithUnmetBodyConditionIsNotAdded(GameTestHelper test) {
        var goat = goat(test);
        try {
            var snapshot = HumanoidTechniqueHost.prepare(goat).body().snapshot();
            var tagged = snapshot.getStructure().getMeridiansList().stream()
                    .filter(meridian -> meridian.getTagsList().contains(LAYER_TAG))
                    .map(meridian -> meridian.getId())
                    .toList();
            test.assertTrue(!tagged.isEmpty(), "测试图纸里没有游炁层经脉，测试前提不成立");
            test.assertTrue(snapshot.getMeridianStatesList().stream()
                            .filter(state -> tagged.contains(state.getId()))
                            .noneMatch(state -> state.getOpening().getStage() == MeridianOpeningStage.OPENED),
                    "夹具出生就开了游炁层，测试前提不成立");
            var readout = read(goat, Optional.empty());
            var ids = readout.known().stream().map(KnownTechnique::getTechnique).map(reference -> reference.getId())
                    .toList();
            test.assertTrue(ids.contains(JAB), "目录没装上（不设条件的那式也不在）：" + ids);
            test.assertTrue(!ids.contains(LOCKED), "没开游炁层却补进了要开脉的天生式：" + ids);
        } finally {
            HumanoidTechniqueHost.removed(goat);
            goat.discard();
        }
        test.succeed();
    }

    private static Mob goat(GameTestHelper test) {
        // 物种夹具的山羊：带标签才认领，出生不开脉，用测试图纸 species_test:body。
        var goat = test.spawn(EntityTypes.GOAT, SPAWN, SPAWN, SPAWN);
        goat.setNoAi(true /* aiDisabled */);
        goat.setOnGround(true /* onGround */);
        goat.setYRot(0);
        goat.setYHeadRot(0);
        goat.addTag(SpeciesHookFixture.CLAIM);
        HumanoidSpeciesBirths.birth(goat, HumanoidTier.MORTAL);
        return goat;
    }

    private static HumanoidRepertoires.Readout read(Mob mob, Optional<HumanoidOpponent> opponent) {
        var body = BodyProtobuf.fromMessage(HumanoidTechniqueHost.prepare(mob).body().snapshot());
        return HumanoidRepertoires.read(mob, body, opponent, id -> false);
    }
}
