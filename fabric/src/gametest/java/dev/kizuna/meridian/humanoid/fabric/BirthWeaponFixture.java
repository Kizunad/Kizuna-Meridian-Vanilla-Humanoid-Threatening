package dev.kizuna.meridian.humanoid.fabric;

import net.fabricmc.api.ModInitializer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;

/** 测试模组登记两件附属兵器：一件挂进混合标签，一件挂进 never_issued_at_birth，核对出生配装都不会抽到。 */
public final class BirthWeaponFixture implements ModInitializer {
    static final Identifier MIXED_TAG = Identifier.fromNamespaceAndPath("meridian_humanoid_test", "mixed_blades");
    static final Identifier ADDON_BLADE = Identifier.fromNamespaceAndPath("meridian_humanoid_test", "addon_only_blade");
    static final Identifier HEIRLOOM_BLADE = Identifier.fromNamespaceAndPath("meridian_humanoid_test", "heirloom_blade");
    static Item addonBlade;
    static Item heirloomBlade;

    @Override
    public void onInitialize() {
        var properties = new Item.Properties().setId(ResourceKey.create(Registries.ITEM, ADDON_BLADE)).stacksTo(1);
        addonBlade = Registry.register(BuiltInRegistries.ITEM, ADDON_BLADE, new Item(properties));
        var heirloom = new Item.Properties().setId(ResourceKey.create(Registries.ITEM, HEIRLOOM_BLADE)).stacksTo(1);
        heirloomBlade = Registry.register(BuiltInRegistries.ITEM, HEIRLOOM_BLADE, new Item(heirloom));
    }
}
