package dev.kizuna.meridian.humanoid.fabric;

import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.backpack3d.api.NpcEquipment;
import dev.kizuna.backpack3d.item.AccessoryItems;
import dev.kizuna.backpack3d.item.ContainerItems;
import dev.kizuna.backpack3d.item.WearableItems;
import dev.kizuna.meridian.fabric.MeridianCommands;
import dev.kizuna.meridian.humanoid.server.BirthOutfit;
import dev.kizuna.meridian.humanoid.server.BirthOutfit.Slot;
import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.PatrollingMonster;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.gamerules.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 无名生人出生时按身份穿原版盔甲：身份表来自数据包 {@code data/<命名空间>/meridian_humanoid/outfit/<身份>.json}，
 * 格式见 {@link #OUTFIT}。身体出生时穿一次，之后随原版装备存档；死后照表里的掉落几率走原版装备掉落。
 * 样子里的 {@code worn} 穿在 BS3D 的层上（Gear 的甲、背包、挂件），死后照 {@code worn_drop} 至多掉一件。
 *
 * <p>有名字的和赴约来客（剧情、重要人物）不随机，等人物卡配固定的一套；带 {@link BirthOutfit#TAG_PREFIX} 标签的照标签穿。</p>
 *
 * <p>GameTest 里默认不随机穿，见 {@link BirthOutfit#GAMETEST_OPT_IN}；剧情人物的固定一套走 {@link #dressAs}，测试里照穿。</p>
 */
public final class BirthOutfits {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_humanoid/outfit");
    private static final String DIRECTORY = "meridian_humanoid/outfit";
    private static final String JSON_SUFFIX = ".json";
    private static final String TARGETS = "targets";
    private static final String OUTFIT_ARGUMENT = "outfit";
    private static final Map<Slot, EquipmentSlot> SLOTS = Map.of(Slot.HEAD, EquipmentSlot.HEAD,
            Slot.CHEST, EquipmentSlot.CHEST, Slot.LEGS, EquipmentSlot.LEGS, Slot.FEET, EquipmentSlot.FEET);
    /** Fabric 的 GameTest 服务端（{@code -Dfabric-api.gametest}）和客户端测试（{@code -Dfabric.client.gametest}）。 */
    private static final boolean GAMETEST = System.getProperty("fabric-api.gametest") != null
            || System.getProperty("fabric.client.gametest") != null;
    /** {@link #dressAs} 穿过一次就记上，随实体存档；同一实体以后再调不补发。故意不以 {@link BirthOutfit#TAG_PREFIX} 开头。 */
    public static final String DRESSED_AS = "meridian_humanoid.dressed_as";
    /** 「前缀 + 部位」：这个部位的原版盔甲是出生时随机穿上的；{@link #dressAs} 换一整套甲时只脱这几件。 */
    static final String BIRTH_PIECE = "meridian_humanoid.birth_piece.";
    /** 「前缀 + 身份 ID」：BS3D 层上的东西是照哪个身份穿的，死后按它的 worn_drop 掉。 */
    static final String WORN_FROM = "meridian_humanoid.worn_from.";
    private static final DynamicCommandExceptionType UNKNOWN_OUTFIT =
            new DynamicCommandExceptionType(id -> Component.literal("没有这个身份：" + id));

    private static final Codec<String> ITEM = Identifier.CODEC.xmap(Identifier::toString, Identifier::parse);
    private static final Codec<HumanoidTier> TIER = Codec.STRING.comapFlatMap(id -> HumanoidTier.fromId(id)
            .map(DataResult::success).orElseGet(() -> DataResult.error(() -> "未知档位：" + id)), HumanoidTier::id);
    private static final Codec<Slot> SLOT = Codec.STRING.comapFlatMap(BirthOutfits::slot,
            slot -> slot.name().toLowerCase(Locale.ROOT));
    private static final Codec<BirthOutfit.Match> MATCH = RecordCodecBuilder.create(instance -> instance.group(
            ITEM.listOf().optionalFieldOf("species", List.of()).forGetter(match -> List.copyOf(match.species())),
            TIER.listOf().optionalFieldOf("tiers", List.of()).forGetter(match -> List.copyOf(match.tiers())),
            Codec.STRING.listOf().optionalFieldOf("any_tag", List.of()).forGetter(match -> List.copyOf(match.anyTag())),
            Codec.BOOL.optionalFieldOf("patrol_leader").forGetter(BirthOutfit.Match::patrolLeader)
    ).apply(instance, (species, tiers, tags, leader) ->
            new BirthOutfit.Match(Set.copyOf(species), Set.copyOf(tiers), Set.copyOf(tags), leader)));
    private static final Codec<BirthOutfit.Wear> WEAR = RecordCodecBuilder.create(instance -> instance.group(
            Codec.DOUBLE.fieldOf("least").forGetter(BirthOutfit.Wear::least),
            Codec.DOUBLE.fieldOf("most").forGetter(BirthOutfit.Wear::most)
    ).apply(instance, BirthOutfit.Wear::new));
    private static final Codec<BirthOutfit.WornDrop> WORN_DROP = RecordCodecBuilder.create(instance -> instance.group(
            Codec.DOUBLE.fieldOf("chance").forGetter(BirthOutfit.WornDrop::chance),
            Codec.DOUBLE.fieldOf("least").forGetter(BirthOutfit.WornDrop::least),
            Codec.DOUBLE.fieldOf("most").forGetter(BirthOutfit.WornDrop::most)
    ).apply(instance, BirthOutfit.WornDrop::new));
    private static final Codec<BirthOutfit.Look> LOOK = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.fieldOf("weight").forGetter(BirthOutfit.Look::weight),
            Codec.unboundedMap(SLOT, ITEM.listOf()).optionalFieldOf("pieces", Map.of())
                    .forGetter(BirthOutfit.Look::pieces),
            ITEM.listOf().listOf().optionalFieldOf("worn", List.of()).forGetter(BirthOutfit.Look::worn)
    ).apply(instance, BirthOutfit.Look::new));

    /** 一份身份文件；ID 取文件名，不写在文件里。 */
    private record Entry(int priority, BirthOutfit.Match match, double dropChance, BirthOutfit.WornDrop wornDrop,
                         BirthOutfit.Wear wear, List<BirthOutfit.Look> looks) {
        BirthOutfit named(String id) {
            return new BirthOutfit(id, priority, match, dropChance, wornDrop, wear, looks);
        }
    }

    private static final Codec<Entry> OUTFIT = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.optionalFieldOf("priority", 0).forGetter(Entry::priority),
            MATCH.fieldOf("match").forGetter(Entry::match),
            Codec.DOUBLE.fieldOf("drop_chance").forGetter(Entry::dropChance),
            WORN_DROP.optionalFieldOf("worn_drop", BirthOutfit.WornDrop.NONE).forGetter(Entry::wornDrop),
            WEAR.fieldOf("wear").forGetter(Entry::wear),
            LOOK.listOf().fieldOf("looks").forGetter(Entry::looks)
    ).apply(instance, Entry::new));

    private static volatile BirthOutfit.Table table = BirthOutfit.Table.EMPTY;

    private BirthOutfits() {
        // 只持有当前收下的身份表；穿戴本身落在原版装备槽里。
    }

    static void initialize() {
        // 开服读一次；/reload 新表不对就留着旧的。
        ServerLifecycleEvents.SERVER_STARTING.register(server -> table = load(server));
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, success) -> {
            if (!success) {
                return;
            }
            try {
                table = load(server);
            } catch (RuntimeException invalid) {
                LOGGER.error("出生穿戴表重载失败，沿用重载前的表：{}", invalid.getMessage(), invalid);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> table = BirthOutfit.Table.EMPTY);
        MeridianCommands.register(MeridianCommands.Branch.HUMANOID, "outfit", MeridianCommands.GAMEMASTER,
                (node, context) -> attach(node));
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof Mob mob && mob.level() instanceof ServerLevel level) {
                dropWorn(level, mob);
            }
        });
    }

    static BirthOutfit.Table table() {
        return table;
    }

    static BirthOutfit.Table load(MinecraftServer server) {
        var files = server.getResourceManager().listResources(DIRECTORY, id -> id.getPath().endsWith(JSON_SUFFIX));
        List<BirthOutfit> outfits = new ArrayList<>();
        for (var file : files.entrySet()) {
            String path = file.getKey().getPath();
            String id = path.substring(DIRECTORY.length() + 1, path.length() - JSON_SUFFIX.length());
            try (Reader reader = file.getValue().openAsReader()) {
                var entry = OUTFIT.parse(JsonOps.INSTANCE, JsonParser.parseReader(reader))
                        .getOrThrow(IllegalArgumentException::new);
                var outfit = entry.named(id);
                requireArmor(outfit);
                requireLayers(outfit);
                outfits.add(outfit);
            } catch (IOException | RuntimeException invalid) {
                throw new IllegalArgumentException("出生穿戴表 " + file.getKey() + "：" + invalid.getMessage(), invalid);
            }
        }
        return new BirthOutfit.Table(outfits);
    }

    private static void requireArmor(BirthOutfit outfit) {
        // 每个候选都要是真物品，且原版就穿在这个部位，不能把胸甲写进头部。
        for (var look : outfit.looks()) {
            look.pieces().forEach((slot, items) -> items.forEach(id -> {
                var item = BuiltInRegistries.ITEM.getOptional(Identifier.parse(id))
                        .orElseThrow(() -> new IllegalArgumentException("没有这个物品：" + id));
                var equippable = new ItemStack(item).get(DataComponents.EQUIPPABLE);
                if (equippable == null || equippable.slot() != SLOTS.get(slot)) {
                    throw new IllegalArgumentException(id + " 不是穿在 " + slot + " 的装备");
                }
            }));
        }
    }

    private static void requireLayers(BirthOutfit outfit) {
        // worn 里只能写 BS3D 登记过的甲、背包、挂件；几件之间抢不抢层，由核对整张表的 GameTest 真穿一遍来查。
        for (var look : outfit.looks()) {
            look.worn().forEach(items -> items.forEach(id -> {
                if (layered(Identifier.parse(id)).isEmpty()) {
                    throw new IllegalArgumentException(id + " 不是能穿在 BS3D 层上的东西");
                }
            }));
        }
    }

    /** 按 ID 造一件新的甲、背包或挂件；不是这三类时为空。容器里不带东西。 */
    private static Optional<ItemStack> layered(Identifier id) {
        var item = BuiltInRegistries.ITEM.getOptional(id);
        if (item.isEmpty()) {
            return Optional.empty();
        }
        var plain = new ItemStack(item.get());
        if (WearableItems.definition(plain) != null) {
            return Optional.of(WearableItems.create(id));
        }
        if (ContainerItems.definition(plain) != null) {
            return Optional.of(ContainerItems.create(id));
        }
        return AccessoryItems.definition(plain) != null ? Optional.of(AccessoryItems.create(id)) : Optional.empty();
    }

    /** 身体刚出生时调用：无名生人按身份穿上，已有东西的槽不动。 */
    static void dressAtBirth(LivingEntity entity, HumanoidSpecies species, HumanoidTier tier) {
        if (!(entity instanceof Mob mob) || mob.isBaby()) {
            return;
        }
        if (GAMETEST && !mob.entityTags().contains(BirthOutfit.GAMETEST_OPT_IN)) {
            // 测试里生成的类人默认光着，见 BirthOutfit#GAMETEST_OPT_IN。
            return;
        }
        var subject = subject(mob, species, tier);
        Optional<BirthOutfit> outfit;
        if (named(mob)) {
            outfit = table.tagged(subject.tags());
        } else {
            outfit = table.resolve(subject);
        }
        outfit.ifPresent(chosen -> {
            var before = armor(mob);
            wear(mob, chosen);
            var after = armor(mob);
            after.removeAll(before);
            after.forEach(slot -> mob.addTag(BIRTH_PIECE + slot.getName()));
        });
    }

    /**
     * 公共入口：剧情、江湖人物照身份 {@code outfit} 穿固定的一套（身份表里该身份只写一种样子、{@code match} 留空）。
     * 出生时随机穿上的原版盔甲，遇到带 {@code worn} 的身份先脱掉，免得皮帽底下再套一顶铁盔。
     * 可以反复调：只往空槽里穿，穿过一次就在实体上记 {@link #DRESSED_AS}，之后再调什么都不做，盔甲打坏、被扒了也不补；
     * 重新到场的是新实体，会再穿一次。同时把身份标签换成这一个，{@code /meridian humanoid outfit} 重穿时还认它。
     * 幼体不穿；身份表里没有这个身份也什么都不做（别的人物没配盔甲是常态）。
     *
     * @return 这次真穿了（或认了身份）返回 true
     */
    public static boolean dressAs(Mob mob, String outfit) {
        if (mob.isBaby() || mob.entityTags().contains(DRESSED_AS)) {
            return false;
        }
        var chosen = table.find(outfit);
        if (chosen.isEmpty()) {
            return false;
        }
        List.copyOf(mob.entityTags()).stream()
                .filter(tag -> tag.startsWith(BirthOutfit.TAG_PREFIX))
                .forEach(mob::removeTag);
        mob.addTag(BirthOutfit.TAG_PREFIX + outfit);
        if (chosen.get().wearsLayers()) {
            SLOTS.values().stream().filter(slot -> mob.removeTag(BIRTH_PIECE + slot.getName()))
                    .forEach(slot -> mob.setItemSlot(slot, ItemStack.EMPTY));
        }
        wear(mob, chosen.get());
        mob.addTag(DRESSED_AS);
        return true;
    }

    /** 有名有姓的人（剧情、来客、命名过的）照人物卡配，不随机。 */
    static boolean named(Mob mob) {
        return mob.hasCustomName() || mob.entityTags().contains(HumanoidVisitors.VISITOR);
    }

    static BirthOutfit.Subject subject(Mob mob, HumanoidSpecies species, HumanoidTier tier) {
        boolean leader = mob instanceof PatrollingMonster patrolling && patrolling.isPatrolLeader();
        return new BirthOutfit.Subject(mob.getUUID(), species.entityId(), tier, mob.entityTags(), leader);
    }

    private static Set<EquipmentSlot> armor(Mob mob) {
        return SLOTS.values().stream().filter(slot -> !mob.getItemBySlot(slot).isEmpty())
                .collect(Collectors.toCollection(HashSet::new));
    }

    static void wear(Mob mob, BirthOutfit outfit) {
        // 只往空槽里穿；剩余耐久按抽到的新旧折成损耗值。
        for (var entry : outfit.dress(mob.getUUID()).entrySet()) {
            var equipment = SLOTS.get(entry.getKey());
            if (!mob.getItemBySlot(equipment).isEmpty()) {
                continue;
            }
            var stack = new ItemStack(BuiltInRegistries.ITEM.getValue(Identifier.parse(entry.getValue().item())));
            age(stack, entry.getValue().remaining());
            mob.setItemSlot(equipment, stack);
            mob.setDropChance(equipment, (float) outfit.dropChance());
        }
        wearLayers(mob, outfit);
    }

    private static void wearLayers(Mob mob, BirthOutfit outfit) {
        var pieces = outfit.dressWorn(mob.getUUID());
        // 身上已经有 BS3D 层上的东西（剧情、命令先穿的）就整套不动，不混搭。
        if (pieces.isEmpty() || !NpcEquipment.worn(mob).isEmpty()) {
            return;
        }
        boolean dressed = false;
        for (var piece : pieces) {
            var stack = layered(Identifier.parse(piece.item())).orElseThrow();
            age(stack, piece.remaining());
            try {
                NpcEquipment.wear(mob, stack);
                dressed = true;
            } catch (IllegalArgumentException taken) {
                // 部位被先放上的原版装备占着：这一件不穿，别的照穿。
                LOGGER.warn("{} 穿不上 {}：{}", mob, piece.item(), taken.getMessage());
            }
        }
        if (dressed) {
            mob.addTag(WORN_FROM + outfit.id());
        }
    }

    private static void age(ItemStack stack, double remaining) {
        if (stack.isDamageableItem()) {
            int max = stack.getMaxDamage();
            stack.setDamageValue(Math.min(max - 1, (int) Math.round(max * (1 - remaining))));
        }
    }

    /** 被玩家打死才掉，掷中也只掉一件，从死时还穿着的里面挑；掉了的从身上拿走。 */
    private static void dropWorn(ServerLevel level, Mob mob) {
        var from = mob.entityTags().stream().filter(tag -> tag.startsWith(WORN_FROM)).findFirst();
        // 和原版「被玩家打死」同一个算法：断气前不久挨过玩家打，流血死的也算。
        if (from.isEmpty() || mob.getLastHurtByPlayerMemoryTime() <= 0
                || !level.getGameRules().get(GameRules.MOB_DROPS)) {
            return;
        }
        var worn = NpcEquipment.worn(mob).stream()
                .filter(piece -> WearableItems.definition(piece.stack()) != null).toList();
        table.find(from.get().substring(WORN_FROM.length()))
                .flatMap(outfit -> outfit.dropWorn(mob.getUUID(), worn.size()))
                .ifPresent(dropped -> {
                    var piece = worn.get(dropped.index());
                    var stack = piece.stack();
                    if (stack.isDamageableItem()) {
                        int before = stack.getDamageValue();
                        age(stack, dropped.remaining());
                        stack.setDamageValue(Math.max(before, stack.getDamageValue()));
                    }
                    NpcEquipment.replaceWearables(mob, Map.of(piece.id(), ItemStack.EMPTY));
                    mob.spawnAtLocation(level, stack);
                });
    }

    private static void attach(LiteralArgumentBuilder<CommandSourceStack> outfit) {
        // /meridian humanoid outfit <实体> [身份]：脱掉四件盔甲和 BS3D 层上的东西，再照身份重穿；不给身份就按出生时认的那一种。
        var targets = Commands.argument(TARGETS, EntityArgument.entities())
                .executes(context -> redress(context, Optional.empty()))
                .then(Commands.argument(OUTFIT_ARGUMENT, StringArgumentType.word())
                        .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                table.outfits().stream().map(BirthOutfit::id), builder))
                        .executes(context -> redress(context, Optional.of(
                                StringArgumentType.getString(context, OUTFIT_ARGUMENT)))));
        outfit.then(targets);
    }

    private static int redress(CommandContext<CommandSourceStack> context, Optional<String> requested)
            throws CommandSyntaxException {
        Optional<BirthOutfit> forced = Optional.empty();
        if (requested.isPresent()) {
            String id = requested.get();
            forced = Optional.of(table.find(id).orElseThrow(() -> UNKNOWN_OUTFIT.create(id)));
        }
        int dressed = 0;
        for (Entity entity : EntityArgument.getEntities(context, TARGETS)) {
            if (!(entity instanceof Mob mob) || !(entity instanceof HumanoidEntityAccess access)) {
                continue;
            }
            var species = HumanoidSpeciesHooks.claimed(mob);
            var body = access.meridian$humanoidBody();
            if (species.isEmpty() || body == null) {
                continue;
            }
            var subject = subject(mob, species.get(), HumanoidTier.of(body.snapshot()));
            var chosen = forced.or(() -> named(mob) ? table.tagged(subject.tags()) : table.resolve(subject));
            SLOTS.values().forEach(slot -> mob.setItemSlot(slot, ItemStack.EMPTY));
            NpcEquipment.clear(mob);
            List.copyOf(mob.entityTags()).stream().filter(tag -> tag.startsWith(WORN_FROM) || tag.startsWith(BIRTH_PIECE))
                    .forEach(mob::removeTag);
            chosen.ifPresent(outfit -> wear(mob, outfit));
            dressed++;
        }
        int count = dressed;
        context.getSource().sendSuccess(() -> Component.literal("已重新配装 " + count + " 人"),
                true /* broadcastToOps */);
        return count;
    }

    private static DataResult<Slot> slot(String name) {
        for (var slot : Slot.values()) {
            if (slot.name().toLowerCase(Locale.ROOT).equals(name)) {
                return DataResult.success(slot);
            }
        }
        return DataResult.error(() -> "未知部位：" + name);
    }
}
