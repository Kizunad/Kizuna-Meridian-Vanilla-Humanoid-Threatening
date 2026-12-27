package dev.kizuna.meridian.humanoid.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** 每个物种按出生档位写明学哪几卷、概率多少；卷可以来自任何已安装的功法目录。 */
public record VolumeTable(Map<String, Map<HumanoidTier, List<Grant>>> species) {
    private static final int BUCKETS = 1_000_000;

    /** 一卷与学到它的概率；withPrerequisites 为真时，抽中它的人连它的全部前置卷一起会，前置卷不用另外抽中。 */
    public record Grant(String volume, double chance, boolean withPrerequisites) {
        public Grant(String volume, double chance) {
            // 平常的卷只抽自己，前置卷没抽中就这次不学。
            this(volume, chance, false);
        }
    }

    public VolumeTable {
        // 表在加载后只读，档位列表一并复制。
        var copied = new HashMap<String, Map<HumanoidTier, List<Grant>>>();
        species.forEach((entityId, tiers) -> copied.put(entityId, Map.copyOf(tiers)));
        species = Map.copyOf(copied);
    }

    public List<String> volumes(String entityId, HumanoidTier tier, UUID entity) {
        // 未列出的物种或档位不学卷，默认表不写凡人档，凡人因此一卷不学；
        // 概率按实体 UUID 与卷 ID 确定性分桶（见 bucket），不动身体生成器的随机序列。
        return species.getOrDefault(entityId, Map.of()).getOrDefault(tier, List.of()).stream()
                .filter(grant -> granted(grant, entity))
                .map(Grant::volume)
                .toList();
    }

    public List<String> volumes(String entityId, HumanoidTier tier, UUID entity,
                                Function<String, List<String>> prerequisites) {
        // 各卷独立分桶，前置卷没抽中而后面那卷抽中时，后面那卷这次不学，免得功法库拒绝整次授卷；
        // requireOrdered 已保证前置卷都列在同一档、排在前面，按表序逐卷看即可。前置卷全是必学（1.0）时结果和上面一样。
        // 写了 withPrerequisites 的卷抽中后先补齐前置卷再学它：一本书学到底的人本来就会前面几卷。
        var chosen = new LinkedHashSet<String>();
        for (Grant grant : species.getOrDefault(entityId, Map.of()).getOrDefault(tier, List.of())) {
            if (granted(grant, entity)) {
                learn(grant, prerequisites, chosen);
            }
        }
        return List.copyOf(chosen);
    }

    public double share(String entityId, HumanoidTier tier, String volume,
                        Function<String, List<String>> prerequisites) {
        // 这一档里真会这一卷的比例：自己抽中的、被后面的卷连带学会的都算，前置卷没学会而学不了的不算。
        // 和分卷走同一步 learn，只把「抽中没有」换成两种结果各占多少；只看和这一卷有牵连的几条，别的书不影响它。
        var needed = new LinkedHashSet<String>();
        addWhole(volume, prerequisites, needed);
        Map<Set<String>, Double> outcomes = Map.of(Set.of(), 1.0);
        for (Grant grant : species.getOrDefault(entityId, Map.of()).getOrDefault(tier, List.of())) {
            var brought = new LinkedHashSet<String>();
            addWhole(grant.volume(), prerequisites, brought);
            if (needed.contains(grant.volume())
                    || grant.withPrerequisites() && !Collections.disjoint(brought, needed)) {
                outcomes = drawn(outcomes, grant, prerequisites, needed);
            }
        }
        double known = outcomes.entrySet().stream()
                .filter(outcome -> outcome.getKey().contains(volume))
                .mapToDouble(Map.Entry::getValue).sum();
        return Math.min(1, known);
    }

    private static Map<Set<String>, Double> drawn(Map<Set<String>, Double> outcomes, Grant grant,
                                                  Function<String, List<String>> prerequisites, Set<String> needed) {
        // 每种「已经会哪几卷」按这一条抽中、没抽中拆成两份，会的卷相同的并在一起；只记要看的那几卷。
        var next = new HashMap<Set<String>, Double>();
        outcomes.forEach((known, weight) -> {
            var learned = new LinkedHashSet<>(known);
            learn(grant, prerequisites, learned);
            learned.retainAll(needed);
            next.merge(known, weight * (1 - grant.chance()), Double::sum);
            next.merge(learned, weight * grant.chance(), Double::sum);
        });
        return next;
    }

    private static void learn(Grant grant, Function<String, List<String>> prerequisites, Set<String> chosen) {
        // 抽中了一条：连带前置的整本补齐，平常的卷要前置卷都已经会了才学。
        if (grant.withPrerequisites()) {
            addWhole(grant.volume(), prerequisites, chosen);
        } else if (chosen.containsAll(prerequisites.apply(grant.volume()))) {
            chosen.add(grant.volume());
        }
    }

    private static void addWhole(String volume, Function<String, List<String>> prerequisites, Set<String> chosen) {
        // 前置卷先加，前置的前置更先；已经会的不重复。前置不成环由功法库的注册表保证。
        prerequisites.apply(volume).forEach(required -> addWhole(required, prerequisites, chosen));
        chosen.add(volume);
    }

    public List<String> listed(String entityId, HumanoidTier tier) {
        // 这一档写着的每一卷，不看概率，按表里的顺序（前置卷在前）；招敌的精锐头目全会。
        return species.getOrDefault(entityId, Map.of()).getOrDefault(tier, List.of()).stream()
                .map(Grant::volume)
                .toList();
    }

    public boolean rare(String volume, double rareChance) {
        // 表里至少有一处授这卷，并且每一处的概率都不超过线，才算稀有卷；只出现在卷轴掉落里、表里没有的不算。
        List<Grant> grants = species.values().stream()
                .flatMap(tiers -> tiers.values().stream())
                .flatMap(List::stream)
                .filter(grant -> grant.volume().equals(volume))
                .toList();
        return !grants.isEmpty() && grants.stream().allMatch(grant -> grant.chance() <= rareChance);
    }

    public VolumeTable plus(VolumeTable added) {
        // 把另一张表的卷接在同一物种同一档的后面；这一档已经有的卷不重复加，先到的那条（连同概率）算数。
        var merged = new HashMap<String, Map<HumanoidTier, List<Grant>>>();
        species.forEach((entityId, tiers) -> merged.computeIfAbsent(entityId, VolumeTable::noTiers).putAll(tiers));
        added.species.forEach((entityId, tiers) -> tiers.forEach((tier, grants) -> merged
                .computeIfAbsent(entityId, VolumeTable::noTiers)
                .merge(tier, grants, VolumeTable::appended)));
        return new VolumeTable(merged);
    }

    private static Map<HumanoidTier, List<Grant>> noTiers(String entityId) {
        // 合并时每个物种一张可写的档位表。
        return new EnumMap<>(HumanoidTier.class);
    }

    private static List<Grant> appended(List<Grant> present, List<Grant> added) {
        // 原有顺序不动，新卷按给出的顺序接在后面。
        var grants = new ArrayList<>(present);
        for (Grant grant : added) {
            if (grants.stream().noneMatch(listed -> listed.volume().equals(grant.volume()))) {
                grants.add(grant);
            }
        }
        return List.copyOf(grants);
    }

    public Set<String> allVolumes() {
        // 启动时据此确认表里每一卷都已在功法注册表中。
        return species.values().stream()
                .flatMap(tiers -> tiers.values().stream())
                .flatMap(List::stream)
                .map(Grant::volume)
                .collect(Collectors.toUnmodifiableSet());
    }

    public void requireInstalled(Predicate<String> installed) {
        // 表里每一卷都必须已在功法注册表中，缺卷直接拒绝装配。
        for (String volume : allVolumes()) {
            if (!installed.test(volume)) {
                throw HumanoidErrors.invalid(HumanoidErrors.BRAIN + ": 学卷未安装 " + volume);
            }
        }
    }

    public void requireOrdered(Function<String, List<String>> prerequisites) {
        // 授卷按表里的顺序逐卷学，前置卷没学会时后面那卷会被功法库拒绝；
        // 所以同一物种同一档里，每一卷的前置卷都要排在它前面，否则启动就失败并报清两卷。
        species.forEach((entityId, tiers) -> tiers.forEach((tier, grants) -> requireOrdered(
                entityId + " " + tier.id(), grants.stream().map(Grant::volume).toList(), prerequisites)));
    }

    private static void requireOrdered(String where, List<String> order,
                                       Function<String, List<String>> prerequisites) {
        // 逐卷查前置卷在这一档里的位置：没列或排在后面都拒绝。
        for (int index = 0; index < order.size(); index++) {
            String volume = order.get(index);
            for (String required : prerequisites.apply(volume)) {
                int position = order.indexOf(required);
                if (position < 0) {
                    throw HumanoidErrors.invalid(HumanoidErrors.BRAIN + ": " + where + " 的学卷 " + volume
                            + " 要先学前置卷 " + required + "，这一档没列");
                }
                if (position > index) {
                    throw HumanoidErrors.invalid(HumanoidErrors.BRAIN + ": " + where + " 的学卷 " + volume
                            + " 排在它的前置卷 " + required + " 前面");
                }
            }
        }
    }

    static boolean granted(Grant grant, UUID entity) {
        // 同一实体对同一卷总落在同一个桶，重复分配结果不变。
        return bucket(entity, grant.volume()) < grant.chance() * BUCKETS;
    }

    static long bucket(UUID entity, String volume) {
        // UUID 高低位和卷 id 逐段过 64 位混合（SplitMix64 收尾）再取模，各卷的桶互不相关；
        // 旧写法 Objects.hash 是 31 进制线性组合，两卷的桶差对所有实体是常数，抽中与否高度相关。
        long h = mix(entity.getMostSignificantBits());
        h = mix(h ^ entity.getLeastSignificantBits());
        h = mix(h ^ fnv(volume));
        return Math.floorMod(h, BUCKETS);
    }

    private static long fnv(String text) {
        // 卷 id 的 UTF-8 字节做 64 位 FNV-1a，跨版本稳定，不依赖 String.hashCode 的 32 位。
        long h = 0xcbf29ce484222325L;
        for (byte b : text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            h = (h ^ (b & 0xff)) * 0x100000001b3L;
        }
        return h;
    }

    private static long mix(long z) {
        z += 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }
}
