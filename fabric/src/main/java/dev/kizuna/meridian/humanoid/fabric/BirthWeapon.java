package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.human.fabric.HumanProjectileItems;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import dev.kizuna.meridian.humanoid.server.VolumePool;
import dev.kizuna.meridian.technique.fabric.TechniqueFabric;
import dev.kizuna.meridian.technique.fabric.world.TechniqueWorldItems;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.HeldItemCategory;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.HeldItemRules;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.ProjectileWeaponCategory;
import dev.kizuna.meridian.technique.protocol.pb.TechniqueMessages.TechniqueDefinition;
import java.util.Comparator;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.StreamSupport;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

record BirthWeapon(HeldItemRules rules, HeldItemCategory category) {
    /** 公开约定：任何附属都可往这个标签里加物品，出生配装一律不发（独有货、剧情遗物）。 */
    static final TagKey<Item> NEVER_ISSUED = TagKey.create(Registries.ITEM,
            Identifier.fromNamespaceAndPath("meridian_humanoid", "never_issued_at_birth"));

    static Optional<BirthWeapon> forVolume(String volumeId) {
        var registry = TechniqueFabric.service().registry();
        var volume = registry.findVolume(volumeId).orElseThrow();
        var references = volume.getTechniquesList();
        var book = registry.bookOf(references.getFirst()).orElseThrow();
        var rules = book.getHeldItemRules();
        var projectile = references.stream().map(ref -> registry.find(ref).orElseThrow())
                .filter(TechniqueDefinition::hasProjectileWeapon)
                .map(TechniqueDefinition::getProjectileWeapon)
                .findFirst().orElse(ProjectileWeaponCategory.PROJECTILE_WEAPON_CATEGORY_UNSPECIFIED);
        return rules.getCategoriesList().stream()
                .filter(entry -> entry.getItemTagsCount() > 0)
                .filter(entry -> entry.getProjectileWeapon() == projectile)
                .min(Comparator.comparingInt(HeldItemCategory::getSelectionPriority))
                .map(entry -> new BirthWeapon(rules, entry));
    }

    boolean matches(ItemStack stack) {
        if (!TechniqueWorldItems.usable(stack) || !TechniqueWorldItems.category(rules, stack).equals(category)) {
            return false;
        }
        return !category.hasProjectileWeapon()
                || HumanProjectileItems.category(stack) == category.getProjectileWeapon();
    }

    ItemStack create(UUID entity, HumanoidTier tier, String volume) {
        var repair = repairMaterial(entity, tier, volume);
        var candidates = category.getItemTagsList().stream()
                .map(id -> TagKey.create(Registries.ITEM, Identifier.parse(id)))
                .flatMap(tag -> StreamSupport.stream(BuiltInRegistries.ITEM.getTagOrEmpty(tag).spliterator(),
                        false /* parallel */))
                .map(Holder::value)
                .distinct()
                .map(ItemStack::new)
                .filter(stack -> !stack.is(NEVER_ISSUED))
                .filter(this::matches)
                .filter(stack -> stack.getMaxStackSize() == 1 && !stack.isEnchanted())
                .toList();
        // 出生只配寻常兵器：别的附属挂进原版标签的独有货（鬼市的断弦弓、无主山斧、刽子手锤）不该随手发给路人。
        // 标签里一件原版的都没有时（只收附属兵器的类别）才从整个标签里抽；点名不发的物品上面已先剔掉，
        // 剔完一件不剩就不发兵器，不退回去抽独有货。
        var common = candidates.stream().filter(BirthWeapon::vanilla).toList();
        if (!common.isEmpty()) {
            candidates = common;
        }
        // 材质档只在兵器分材质时有意义（斧、剑、矛）。标签里没有一件能用抽中的材料修时（重锤用旋风棒修），
        // 退回整个标签里抽，免得学了卷却永远配不上兵器。
        var graded = candidates.stream().filter(stack -> repair.isEmpty() || stack.isValidRepairItem(repair)).toList();
        return (graded.isEmpty() ? candidates : graded).stream()
                .min(Comparator.comparingDouble(stack -> VolumePool.sample(entity, "weapon/" + volume + "/"
                        + BuiltInRegistries.ITEM.getKey(stack.getItem()))))
                .orElse(ItemStack.EMPTY);
    }

    private static boolean vanilla(ItemStack stack) {
        return "minecraft".equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace());
    }

    private ItemStack repairMaterial(UUID entity, HumanoidTier tier, String volume) {
        if (category.hasProjectileWeapon()) {
            return ItemStack.EMPTY;
        }
        var config = HumanoidBrain.config().volumePool().materials();
        if (VolumePool.sample(entity, "diamond/" + volume) < config.diamondChance()) {
            return new ItemStack(Items.DIAMOND);
        }
        if (tier == HumanoidTier.TRUE_QI
                || VolumePool.sample(entity, "iron/" + volume) < config.wanderingIronChance()) {
            return new ItemStack(Items.IRON_INGOT);
        }
        return new ItemStack(Items.COBBLESTONE);
    }
}
