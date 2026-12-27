package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.BirthOutfit;
import dev.kizuna.meridian.inventory.MobInventories;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;

/**
 * 生人出生时随身带的伤药和干粮：按实体类型查战利品表 {@code meridian_humanoid:birth_kit/<实体路径>}，没有表的不带。
 * 发在自己的背囊里，用掉就少，死了照背囊的规矩掉。僵尸、骷髅没有表。GameTest 里默认不发，和出生穿戴同一个开关。
 */
final class BirthKits {
    private static final boolean GAMETEST = System.getProperty("fabric-api.gametest") != null
            || System.getProperty("fabric.client.gametest") != null;

    private BirthKits() {
        // 只有静态入口。
    }

    static void giveAtBirth(LivingEntity entity) {
        if (!(entity instanceof Mob mob) || mob.isBaby() || !MobInventories.supports(mob)
                || GAMETEST && !mob.entityTags().contains(BirthOutfit.GAMETEST_OPT_IN)) {
            return;
        }
        var level = (ServerLevel) mob.level();
        var type = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType());
        var table = level.getServer().reloadableRegistries().getLootTable(ResourceKey.create(Registries.LOOT_TABLE,
                Identifier.fromNamespaceAndPath("meridian_humanoid", "birth_kit/" + type.getPath())));
        if (table == LootTable.EMPTY) {
            return;
        }
        var inventory = MobInventories.inventory(mob);
        // 装不下的就算没带。
        table.getRandomItems(new LootParams.Builder(level).create(LootContextParamSets.EMPTY)).forEach(inventory::insert);
    }
}
