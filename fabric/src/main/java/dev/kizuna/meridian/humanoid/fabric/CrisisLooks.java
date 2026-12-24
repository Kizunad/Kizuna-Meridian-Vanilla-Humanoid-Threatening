package dev.kizuna.meridian.humanoid.fabric;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.entity.Mob;

/**
 * 来敌长什么样：别的附属按队伍表 ID 登记一份外观，这张表派来的人一现身就照它打扮（换皮肤、挂东西）。
 * 本仓不认识皮肤，只管在什么时候、对谁调；没登记的队伍表照原版模样来。
 */
public final class CrisisLooks {
    private static final Map<String, Look> LOOKS = new ConcurrentHashMap<>();

    private CrisisLooks() {
        // 只有静态登记表。
    }

    /** 一张队伍表的打扮。 */
    @FunctionalInterface
    public interface Look {
        /**
         * 这个人已经出生、进了世界，名字、档位和会的卷都定了，玩家还看不见他。
         *
         * @param raider 来人
         * @param leader 是不是头目；记仇的人带队时按他原先那张队伍表调，随从仍按这一场的队伍表调
         */
        void dress(Mob raider, boolean leader);
    }

    /**
     * 登记一张队伍表的外观，只在模组初始化时调。一张表只能登记一次。
     *
     * @param party 队伍表 ID，如 {@code meridian_humanoid:covetous}
     */
    public static void register(String party, Look look) {
        Objects.requireNonNull(party, "party");
        Objects.requireNonNull(look, "look");
        if (LOOKS.putIfAbsent(party, look) != null) {
            throw new IllegalArgumentException("队伍表 " + party + " 的外观登记了两次");
        }
    }

    /** 这张队伍表有没有登记外观；内容仓的测试拿它核对有没有漏的。 */
    public static boolean registered(String party) {
        return LOOKS.containsKey(party);
    }

    static void dress(String party, Mob raider, boolean leader) {
        // 没登记的不动。
        Look look = LOOKS.get(party);
        if (look != null) {
            look.dress(raider, leader);
        }
    }
}
