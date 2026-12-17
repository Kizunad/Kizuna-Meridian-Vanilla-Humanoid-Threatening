package dev.kizuna.meridian.humanoid.server;

import dev.kizuna.meridian.human.server.HumanBirth;
import dev.kizuna.meridian.human.server.HumanContent;
import dev.kizuna.meridian.protocol.BodyProtobuf;
import dev.kizuna.meridian.protocol.HealthProtobuf;
import dev.kizuna.meridian.protocol.pb.BodyMessages.BodySnapshot;
import dev.kizuna.meridian.protocol.pb.BodyMessages.HealthTarget;
import dev.kizuna.meridian.protocol.pb.BodyMessages.TimeCursor;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageBody;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageContext;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageKind;
import dev.kizuna.meridian.protocol.pb.HealthMessages.DamageResolution;
import dev.kizuna.meridian.server.BodyDamageHandler;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 类人伤害策略的字节入口和对象入口：内置、永不死亡、自带死亡裁决三类物种，同一上下文给出逐字段相同的方案。 */
public class HumanoidDamageEntryTest {
    private static final String NEVER_ID = "damage_entry_test:never";
    private static final String VERDICT_ID = "damage_entry_test:verdict";
    private static final String PROFILE = """
            [species."%s".profile]
            true_qi_base_probability = 0.0
            opening_count_multiplier = 1.0
            fill_multiplier = 1.0
            wall_fill_multiplier = 1.0
            arm_opening_weight = 1.0
            foot_opening_weight = 1.0
            """;
    private static final String NEVER_ENTRY = """
            [species."%s"]
            template = "human:adult"
            default_tier = "mortal"
            death_rule = "never"
            brain = false
            """;
    private static final String PLAIN_ENTRY = """
            [species."%s"]
            template = "human:adult"
            default_tier = "true_qi"
            """;

    @Test
    public void bothEntriesAgreeForEverySpeciesKind() {
        var never = HumanoidSpeciesDefinitions.registerAll(entry(NEVER_ENTRY, NEVER_ID)).get(0);
        // 裁决：头部归零才算死，和人体规则不同，能看出改判确实生效。
        var verdict = HumanoidSpeciesDefinitions.registerAll(entry(PLAIN_ENTRY, VERDICT_ID),
                new SpeciesBodyRules(null, (wounded, human) -> wounded.getPartStatesList().stream()
                        .anyMatch(part -> part.getId().equals("head") && part.getHp() == 0))).get(0);
        var lethalSeen = new ArrayList<Boolean>();
        for (HumanoidSpecies species : List.of(HumanoidSpecies.VILLAGER, never, verdict)) {
            BodyDamageHandler handler = HumanoidDamagePolicy.forSpecies(species);
            for (DamageContext context : contexts()) {
                DamageResolution bytes = HealthProtobuf.decodeResolution(
                        handler.resolve(HealthProtobuf.encodeContext(context)));
                DamageResolution object = handler.resolve(context);
                assertEquals(species.entityId(), bytes, object);
                if (species == never) {
                    assertFalse(object.getLethal());
                }
                lethalSeen.add(object.getLethal());
            }
        }
        assertTrue("至少有一击判死，改判路径才算验到", lethalSeen.contains(true));
    }

    private static List<DamageContext> contexts() {
        var body = body();
        var contexts = new ArrayList<DamageContext>();
        for (String part : List.of("head", "left_upper_arm", "chest")) {
            for (double hp : new double[]{2, 500}) {
                for (DamageKind kind : List.of(DamageKind.BLUNT, DamageKind.CUTTING, DamageKind.PIERCING)) {
                    contexts.add(DamageContext.newBuilder().setBody(body).setDamage(DamageBody.newBuilder()
                            .setSourceId("test:hit").setDamageType("test:direct").setKind(kind)
                            .setHit(HealthTarget.newBuilder().setPartId(part)).setDamageHp(hp)).build());
                }
            }
        }
        return contexts;
    }

    private static BodySnapshot body() {
        // 出生用正式人体内容，和类人宿主同一份模板。
        var template = HumanContent.bundle().getTemplates(0);
        TimeCursor time = TimeCursor.newBuilder().setDomain("test:world").setEpoch("damage_entry")
                .setElapsedMillis(0).build();
        return BodyProtobuf.toMessage(BodyProtobuf.decodeSnapshot(HumanBirth.candidate(template, "damage_entry", time)));
    }

    private static String entry(String entry, String entityId) {
        return entry.formatted(entityId) + PROFILE.formatted(entityId);
    }
}
