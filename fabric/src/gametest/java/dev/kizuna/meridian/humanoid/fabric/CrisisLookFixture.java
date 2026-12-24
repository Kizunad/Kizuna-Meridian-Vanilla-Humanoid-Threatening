package dev.kizuna.meridian.humanoid.fabric;

import net.fabricmc.api.ModInitializer;
import net.minecraft.world.entity.Mob;

/** 给测试队伍表和通用队伍表各登记一份外观：不换皮肤，只打一个标签，写明按哪张表、当头目还是随从打扮的。 */
public final class CrisisLookFixture implements ModInitializer {
    private static final String TAG = "crisis_look_fixture.";

    @Override
    public void onInitialize() {
        register("meridian_humanoid_test:feud", "feud");
        register("meridian_humanoid:covetous", "covetous");
    }

    private static void register(String party, String look) {
        CrisisLooks.register(party, (raider, leader) ->
                raider.addTag(TAG + look + (leader ? "/leader" : "/follower")));
    }

    /** 这个人照哪份打扮的；没打扮过是空串，打扮了不止一次就连着写。 */
    static String worn(Mob raider) {
        return String.join(" ", raider.entityTags().stream().filter(tag -> tag.startsWith(TAG))
                .map(tag -> tag.substring(TAG.length())).sorted().toList());
    }
}
