package dev.kizuna.meridian.humanoid.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 一种身份出生时穿什么：从几种「样子」里按权重抽一种（多数只是一件胸甲，或者什么都不穿），样子里每个部位从候选里挑一件，
 * 新旧在区间内。抽签只看实体 UUID 和身份 ID，同一个人每次抽出来都一样。
 *
 * <p>身份由 {@link Match} 认：物种、档位、记分板标签、是不是巡逻队头目；几种身份都认得上时取优先级高的。</p>
 */
public record BirthOutfit(String id, int priority, Match match, double dropChance, WornDrop wornDrop, Wear wear,
                          List<Look> looks) {
    /** 实体带「前缀 + 身份 ID」的记分板标签时直接按这一身份穿，不看物种和档位；剧情、结构和命令靠这个指定。 */
    public static final String TAG_PREFIX = "meridian_humanoid.outfit.";
    /**
     * GameTest 服务端里生成的类人默认不随机穿（不然量甲、负重、速度、外观的用例都要看运气）；
     * 专测出生穿戴的用例出生前给实体打这个标签才照常穿。故意不以 {@link #TAG_PREFIX} 开头，不会被当成身份。
     */
    public static final String GAMETEST_OPT_IN = "meridian_humanoid.gametest_outfit";

    public enum Slot { HEAD, CHEST, LEGS, FEET }

    /** 认身份的条件；集合为空表示不限。物种也为空的身份只能靠标签指定。 */
    public record Match(Set<String> species, Set<HumanoidTier> tiers, Set<String> anyTag, Optional<Boolean> patrolLeader) {
        public Match {
            species = Set.copyOf(species);
            tiers = Set.copyOf(tiers);
            anyTag = Set.copyOf(anyTag);
            Objects.requireNonNull(patrolLeader, "patrolLeader");
        }

        boolean accepts(Subject subject) {
            return species.contains(subject.species())
                    && (tiers.isEmpty() || tiers.contains(subject.tier()))
                    && (anyTag.isEmpty() || subject.tags().stream().anyMatch(anyTag::contains))
                    && patrolLeader.map(wanted -> wanted == subject.patrolLeader()).orElse(true);
        }
    }

    /** 出生时剩余耐久的比例区间，[least, most]；1 是全新。 */
    public record Wear(double least, double most) {
        public Wear {
            if (!(least > 0) || !(most <= 1) || least > most) {
                throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": 新旧区间要在 (0, 1] 内且下限不大于上限");
            }
        }
    }

    /**
     * BS3D 那几层上的东西死后怎么掉：整个人掷一次 chance，中了从还穿着的里面挑一件，最多一件；
     * 掉出来的耐久剩 [least, most] 之间，原来就更破的照原样。chance 为 0 就是不掉。
     */
    public record WornDrop(double chance, double least, double most) {
        public static final WornDrop NONE = new WornDrop(0, 1, 1);

        public WornDrop {
            if (!(chance >= 0 && chance <= 1)) {
                throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": worn_drop 的几率要在 [0, 1] 内");
            }
            if (!(least > 0) || !(most <= 1) || least > most) {
                throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": worn_drop 的耐久区间要在 (0, 1] 内且下限不大于上限");
            }
        }
    }

    /** 掉的是还穿着的第几件，掉出来剩多少耐久。 */
    public record Dropped(int index, double remaining) { }

    /**
     * 一种样子：权重、原版盔甲各部位的候选物品 ID，和 BS3D 层上（甲、披风、背包、挂件）的一件件东西，
     * 每件从自己那几个候选里挑一个。两样都空就是什么都不穿。
     */
    public record Look(int weight, Map<Slot, List<String>> pieces, List<List<String>> worn) {
        /** 只穿原版盔甲的样子。 */
        public Look(int weight, Map<Slot, List<String>> pieces) {
            this(weight, pieces, List.of());
        }

        public Look {
            if (weight <= 0) {
                throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": 样子的权重要大于 0");
            }
            Map<Slot, List<String>> copy = new EnumMap<>(Slot.class);
            pieces.forEach((slot, items) -> {
                if (items.isEmpty()) {
                    throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": " + slot + " 没有候选");
                }
                copy.put(slot, List.copyOf(items));
            });
            pieces = Map.copyOf(copy);
            if (worn.stream().anyMatch(List::isEmpty)) {
                throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": worn 里有一件没有候选");
            }
            worn = worn.stream().map(List::copyOf).toList();
        }
    }

    /** 抽身份要看的实体事实。 */
    public record Subject(UUID entity, String species, HumanoidTier tier, Set<String> tags, boolean patrolLeader) {
        public Subject {
            tags = Set.copyOf(tags);
        }
    }

    /** 抽出来的一件：物品 ID 和剩余耐久比例。 */
    public record Piece(String item, double remaining) { }

    /** 不掉 BS3D 层上东西的身份。 */
    public BirthOutfit(String id, int priority, Match match, double dropChance, Wear wear, List<Look> looks) {
        this(id, priority, match, dropChance, WornDrop.NONE, wear, looks);
    }

    public BirthOutfit {
        if (id.isBlank() || !id.chars().allMatch(BirthOutfit::tagCharacter)) {
            throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": 身份 ID 只能用小写字母、数字和下划线：" + id);
        }
        if (!(dropChance >= 0 && dropChance <= 1)) {
            throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": " + id + " 的掉落几率要在 [0, 1] 内");
        }
        if (looks.isEmpty()) {
            throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": " + id + " 没有样子");
        }
        Objects.requireNonNull(match, "match");
        Objects.requireNonNull(wear, "wear");
        Objects.requireNonNull(wornDrop, "wornDrop");
        looks = List.copyOf(looks);
    }

    /** 按 UUID 抽一种样子，再逐部位挑件、定新旧。抽中「什么都不穿」时为空表。 */
    public Map<Slot, Piece> dress(UUID entity) {
        var look = look(entity);
        Map<Slot, Piece> dressed = new EnumMap<>(Slot.class);
        look.pieces().forEach((slot, items) -> dressed.put(slot,
                pick(entity, "outfit/" + id + "/" + slot.name().toLowerCase(Locale.ROOT), items)));
        return dressed;
    }

    /** 同一种样子里 BS3D 层上的几件，按表里写的先后穿。 */
    public List<Piece> dressWorn(UUID entity) {
        var worn = look(entity).worn();
        List<Piece> dressed = new ArrayList<>();
        for (int index = 0; index < worn.size(); index++) {
            dressed.add(pick(entity, "outfit/" + id + "/worn/" + index, worn.get(index)));
        }
        return dressed;
    }

    private Piece pick(UUID entity, String key, List<String> items) {
        double remaining = wear.least() + (wear.most() - wear.least()) * VolumePool.sample(entity, key + "/wear");
        return new Piece(items.get(index(entity, key, items.size())), remaining);
    }

    private static int index(UUID entity, String key, int size) {
        return Math.min(size - 1, (int) (VolumePool.sample(entity, key) * size));
    }

    /** 死的时候还穿着 count 件，掉哪一件；没掷中或已经不剩什么时为空。 */
    public Optional<Dropped> dropWorn(UUID entity, int count) {
        String key = "outfit/" + id + "/drop";
        if (count <= 0 || VolumePool.sample(entity, key) >= wornDrop.chance()) {
            return Optional.empty();
        }
        double remaining = wornDrop.least()
                + (wornDrop.most() - wornDrop.least()) * VolumePool.sample(entity, key + "/wear");
        return Optional.of(new Dropped(index(entity, key + "/piece", count), remaining));
    }

    /** 有没有哪种样子会穿 BS3D 层上的东西。 */
    public boolean wearsLayers() {
        return looks.stream().anyMatch(look -> !look.worn().isEmpty());
    }

    Look look(UUID entity) {
        int total = looks.stream().mapToInt(Look::weight).sum();
        double roll = VolumePool.sample(entity, "outfit/" + id) * total;
        for (var look : looks) {
            roll -= look.weight();
            if (roll < 0) {
                return look;
            }
        }
        return looks.getLast();
    }

    /** 某一部位出现的概率，按权重算；统计用。 */
    public double chance(Slot slot) {
        int total = looks.stream().mapToInt(Look::weight).sum();
        int with = looks.stream().filter(look -> look.pieces().containsKey(slot)).mapToInt(Look::weight).sum();
        return with / (double) total;
    }

    /** 一张身份表：标签指定的优先，否则取认得上的身份里优先级最高的，同级按 ID 排在前的。 */
    public record Table(List<BirthOutfit> outfits) {
        public static final Table EMPTY = new Table(List.of());

        public Table {
            outfits = outfits.stream().sorted(Comparator.comparing(BirthOutfit::id)).toList();
            List<String> seen = new ArrayList<>();
            for (var outfit : outfits) {
                if (seen.contains(outfit.id())) {
                    throw HumanoidErrors.invalid(HumanoidErrors.OUTFIT + ": 身份 ID 重复：" + outfit.id());
                }
                seen.add(outfit.id());
            }
        }

        public Optional<BirthOutfit> find(String id) {
            return outfits.stream().filter(outfit -> outfit.id().equals(id)).findFirst();
        }

        public Optional<BirthOutfit> resolve(Subject subject) {
            var tagged = tagged(subject.tags());
            if (tagged.isPresent()) {
                return tagged;
            }
            return outfits.stream()
                    .filter(outfit -> outfit.match().accepts(subject))
                    .max(Comparator.comparingInt(BirthOutfit::priority)
                            .thenComparing(BirthOutfit::id, Comparator.reverseOrder()));
        }

        /** 恰好指向一个已知身份的标签才算；写错或指了两个都当没指定。 */
        public Optional<BirthOutfit> tagged(Collection<String> tags) {
            List<BirthOutfit> named = tags.stream()
                    .filter(tag -> tag.startsWith(TAG_PREFIX))
                    .flatMap(tag -> find(tag.substring(TAG_PREFIX.length())).stream())
                    .distinct()
                    .toList();
            return named.size() == 1 ? Optional.of(named.getFirst()) : Optional.empty();
        }
    }

    private static boolean tagCharacter(int character) {
        return character >= 'a' && character <= 'z' || character >= '0' && character <= '9' || character == '_';
    }
}
