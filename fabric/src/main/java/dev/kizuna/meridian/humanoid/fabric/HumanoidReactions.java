package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.playeranimation.mobs.MobAnimationServer;
import dev.kizuna.playeranimation.mobs.MobClipIndex;
import dev.kizuna.playeranimation.mobs.MobIdlePoses;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.util.LandRandomPos;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.illager.AbstractIllager;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 剧情人物挨打的反应（用户 12-15：「剧情NPC要么会逃遁要么会反击，不能一直站着呢等玩家打死」）。
 *
 * <p>内容附属在初始化时 {@link #define} 一条人物配置（还手、逃、先求饶再逃、只求饶、护着东西求饶，喊哪组话，
 * 逃了多久回来，低血时要不要改逃），人到场时 {@link #assign} 给他。之后被人打一下（真掉了血），这里就让他按配置动起来：
 * 还手的用他自己的功法和兵器打回去；逃的背离打他的人往人多处或屋里跑，边跑边喊，附近的守卫和同伴来帮；
 * 求饶的先停下来求，再挨打才跑。人跑出视线以后：一次性的路人就此走掉；有岗位的（坐店、摆摊、坐镇）躲一阵再走回岗位，
 * 不会就此不见把剧情卡死。</p>
 *
 * <p>剧情自己有挨打的戏（掀桌、比试、夺卷）时先听 {@link #STRUCK}，返回真就由剧情接手，这里不再动他；
 * 反应开始、躲好、回到岗位、走掉时发 {@link #CHANGED}，剧情据此收场或续场。反应期间剧情别去摆他的站位，先问 {@link #busy}。</p>
 *
 * <p>配置的类别和反应时的状态都记在实体标签上，重进服、区块重载照样认得；正在跑、正在打的那一段只在内存里，
 * 重载后没跑完的一律当「躲好了」处理：有岗位的过一阵走回去，没岗位的走远消失。服务端主线程读写。</p>
 */
public final class HumanoidReactions {
    /** 反应的类别。 */
    public enum Kind {
        /** 还手：用自己的功法和兵器打回去；血掉到配置的线以下改逃。 */
        FIGHT,
        /** 逃：背离打他的人跑，边跑边喊救命。 */
        FLEE,
        /** 先停下求饶，再挨打就逃。 */
        PLEAD_THEN_FLEE,
        /** 只求饶、不跑：被绑着、躺着起不来、垂死的人。 */
        PLEAD,
        /** 护着怀里的东西求饶，再挨打就抱着东西逃（路人行商、挑担的这类）。 */
        GUARD_PLEAD
    }

    /** 反应进行到哪一步（{@link #CHANGED} 发出去的）。 */
    public enum Phase {
        /** 开始求饶。 */
        PLEADING,
        /** 开始逃。 */
        FLEEING,
        /** 开始还手。 */
        FIGHTING,
        /** 跑出视线、躲好了；有岗位的过一阵会走回去。 */
        HIDDEN,
        /** 走回岗位站定了（AI 已关，交还剧情）。 */
        RETURNED,
        /** 一次性的人跑远、没人看见时消失了。 */
        GONE
    }

    /**
     * 一位人物的反应配置。
     *
     * @param kind 类别
     * @param lines 喊话的翻译键前缀：要有 {@code <前缀>.flee.1..3}、{@code .plead.1..3}、{@code .fight.1..2}、{@code .help.1..2}
     *              里这一类用得到的几条；为空用通用的那一套（{@link #DEFAULT_LINES}）
     * @param returnAfterTicks 躲好以后过多少刻走回岗位；0 是一次性的人，躲好就走远消失
     * @param fleeBelow 还手的人血量掉到最大值的几成以下改逃；0 是打到底
     * @param guard 是不是看场子的人：附近有人在逃、在求饶，他就过去打那个动手的人
     */
    public record Profile(Kind kind, String lines, int returnAfterTicks, float fleeBelow, boolean guard) {
        public Profile {
            if (kind == null || returnAfterTicks < 0 || fleeBelow < 0 || fleeBelow >= 1) {
                throw new IllegalArgumentException("反应配置不对：" + kind + "，回来 " + returnAfterTicks
                        + " 刻，" + fleeBelow + " 成血改逃");
            }
        }
    }

    /** 剧情先看这一下：返回真表示剧情自己接手（比试、掀桌、夺卷……），这里不再动他。 */
    @FunctionalInterface
    public interface Struck {
        boolean struck(Mob mob, LivingEntity attacker, DamageSource source);
    }

    /** 反应走到了哪一步。 */
    @FunctionalInterface
    public interface Changed {
        void changed(Mob mob, Phase phase, LivingEntity attacker);
    }

    public static final Event<Struck> STRUCK = EventFactory.createArrayBacked(Struck.class,
            listeners -> (mob, attacker, source) -> {
                for (Struck listener : listeners) {
                    if (listener.struck(mob, attacker, source)) {
                        return true;
                    }
                }
                return false;
            });

    public static final Event<Changed> CHANGED = EventFactory.createArrayBacked(Changed.class,
            listeners -> (mob, phase, attacker) -> {
                for (Changed listener : listeners) {
                    listener.changed(mob, phase, attacker);
                }
            });

    /** 通用喊话（平实稿，待 Gemini）。 */
    public static final String DEFAULT_LINES = "meridian_humanoid.react";
    /** 这几类各有几句。 */
    static final int FLEE_LINES = 3;
    static final int PLEAD_LINES = 3;
    static final int FIGHT_LINES = 2;
    static final int HELP_LINES = 2;

    /** 剪辑名（动作需求单见会话仓 handoff/i5-c4-c8-work/npc-react/ACTIONS.md）；剪辑还没进 PA 时不播，不借别的。 */
    static final String CLIP_PANIC = "gesture_react_panic";
    static final String CLIP_PLEAD = "gesture_react_plead";
    static final String CLIP_GUARD_PLEAD = "gesture_react_guard_plead";
    /**
     * 空手的人还手：上步、捋袖、攥拳上架。兵器已经在手的人不播抽兵器那段（刀在手里还去腰间抽是假的）：有自己的提兵起架
     * （{@link #raises}）就播那段，没有的直接进战斗架势。
     */
    static final String CLIP_DRAW_BARE = "gesture_react_draw_bare";
    /** 跪着求饶的人起身逃：跪 → 站，接惊逃。 */
    static final String CLIP_PLEAD_RISE = "gesture_react_plead_rise";
    /** 袍服骨架（村民、流浪商人、女巫、灾厄村民）的那一版。 */
    private static final String ROBED = "_robed";

    static final String PROFILE_TAG = "meridian_humanoid.react.profile=";
    static final String SIDE_TAG = "meridian_humanoid.react.side=";
    static final String HOME_TAG = "meridian_humanoid.react.home=";
    static final String RAISE_TAG = "meridian_humanoid.react.raise=";
    /** 反应还没收场（在求、在跑、在打、在躲）；重载后据此接着走回岗位或走掉。 */
    static final String AWAY_TAG = "meridian_humanoid.react.away";
    /** 躲好以后到这一刻（主世界游戏时间）走回岗位。 */
    static final String BACK_TAG = "meridian_humanoid.react.back=";

    private static final int STEP = 5;
    /** 求这么久没再挨打就趁机跑；剪辑更长的等它播完再加 {@link #PLEAD_LINGER}。 */
    private static final int PLEAD_TICKS = 80;
    private static final int PLEAD_LINGER = 20;
    /** 跑出这么远、打他的人又看不见他满这么久，算躲好了。 */
    private static final double SAFE = 24;
    private static final int SAFE_TICKS = 60;
    /** 跑了这么久还没甩掉也停下躲着（离打他的人至少 {@link #SAFE_MIN} 格）。 */
    private static final int FLEE_LIMIT = 600;
    private static final double SAFE_MIN = 12;
    /** 空地上一直被看见也不跑得比这更远：跑到这里就停下躲着，回岗的路不至于长过寻路范围。 */
    private static final double FLEE_FAR = 40;
    /** 回岗一段只走这么远（村民寻路够得着），到了再走下一段。 */
    private static final int LEG = 16;
    private static final int STUCK_TICKS = 40;
    /** 还手的人：对手离开这么远或看不见满这么久就收手。 */
    private static final double FIGHT_LEASH = 24;
    private static final int LOST_TICKS = 100;
    /** 喊话的间隔。 */
    private static final int SHOUT_EVERY = 60;
    /** 喊话能听见几格。 */
    private static final double HEARING = 24;
    /** 同伴、守卫在几格内会来帮。 */
    private static final double HELP_RADIUS = 20;
    /** 往空地跑时取几个点来挑。 */
    private static final int AWAY_TRIES = 6;
    /** 往人多处跑：在几格内找人堆。 */
    private static final double CROWD_RADIUS = 32;
    private static final double RETURN_PACE = 0.65;
    private static final double ARRIVED = 1.2;
    private static final int RETURN_LIMIT = 1200;
    /** 回岗时导航停下、离岗位不到这么远：照直走完最后几步。 */
    private static final double LAST_STRETCH = 3;
    /** 回岗途中每隔这么多刻记一行日志，走不回去时好查。 */
    private static final int RETURN_REPORT = 200;
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("meridian_humanoid/reactions");

    private static final Map<String, Profile> PROFILES = new HashMap<>();
    private static final Map<UUID, Episode> EPISODES = new HashMap<>();
    /** 正播着反应剪辑的人。剪辑都停在末帧，不叫停就一直盖着底下的走、跑和架势。 */
    private static final Map<UUID, Showing> SHOWING = new HashMap<>();

    /** 播着的几段（起身盖在跪姿上面，一起收）和收掉的服务器刻；跪着求的一直留着。 */
    private record Showing(Mob mob, List<String> clips, long until) { }

    private enum State { PLEADING, FLEEING, FIGHTING, HIDING, RETURNING }

    private static final class Episode {
        private Mob mob;
        private final Profile profile;
        private State state;
        private UUID attacker;
        private int since;
        private int quiet;
        private int lastShout = Integer.MIN_VALUE / 2;
        private int shouts;
        private boolean pleaded;
        /** 惊慌、起身那一下还没播完：脚下站着，播完才撒腿（边播边挪就是滑行）。 */
        private boolean starting;
        /** 求饶最少求到第几刻。 */
        private int pleadFor = PLEAD_TICKS;
        /** 剧情收场叫他回岗（不是挨打后回岗）：两头都没人看见时不必先走满时限，当场回到岗位。 */
        private boolean sent;
        /** 回岗时离岗位最近到过几格、上次量的刻：隔 {@link #STUCK_TICKS} 没走近就另找一段路。 */
        private double nearest = Double.MAX_VALUE;
        private int checked;

        private Episode(Mob mob, Profile profile) {
            this.mob = mob;
            this.profile = profile;
        }
    }

    private HumanoidReactions() { }

    /** 登记一位人物的反应配置；同一个键登记两次是附属之间撞了键，直接失败。 */
    public static void define(String id, Profile profile) {
        if (id.isBlank() || id.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("反应配置的键不能空、不能带空格：「" + id + "」");
        }
        if (PROFILES.putIfAbsent(id, profile) != null) {
            throw new IllegalStateException("反应配置撞键：" + id);
        }
    }

    /** 这个键登记过的配置。 */
    public static Optional<Profile> profile(String id) {
        return Optional.ofNullable(PROFILES.get(id));
    }

    /**
     * 给这个人挂上反应配置。{@code side} 是同一伙人的记号（同一场戏的人用同一个，例如案号），同伙挨打会互相来帮、一起惊；
     * {@code home} 是他的岗位，有岗位的人躲够了走回这里，为空就没有岗位。
     */
    public static void assign(Mob mob, String profile, String side, BlockPos home) {
        if (!PROFILES.containsKey(profile)) {
            throw new IllegalArgumentException("没登记的反应配置：" + profile);
        }
        clearTags(mob, PROFILE_TAG);
        clearTags(mob, SIDE_TAG);
        clearTags(mob, HOME_TAG);
        mob.addTag(PROFILE_TAG + profile);
        if (side != null && !side.isEmpty()) {
            mob.addTag(SIDE_TAG + side);
        }
        if (home != null) {
            mob.addTag(HOME_TAG + home.asLong());
        }
    }

    /**
     * 这个人提着兵器来，转敌对时播他自己的提兵起架 {@code clip}（播一遍就收，接战斗架势）。一段只给一位角色，
     * 别的提着兵器的人不借，没有自己的就不设。
     */
    public static void raises(Mob mob, String clip) {
        if (clip.isBlank() || clip.indexOf(' ') >= 0) {
            throw new IllegalArgumentException("起架剪辑名不对：「" + clip + "」");
        }
        clearTags(mob, RAISE_TAG);
        mob.addTag(RAISE_TAG + clip);
    }

    /** 这个人此刻是不是在反应里（在求、在跑、在打、在躲、在往回走）：剧情这时别去摆他的站位。 */
    public static boolean busy(Mob mob) {
        return EPISODES.containsKey(mob.getUUID()) || mob.entityTags().contains(AWAY_TAG);
    }

    /** 求饶、逃、躲、往回走的时候脚下归反应管：人形大脑和原版日常别再给他派路。还手时照旧交给大脑打。 */
    static boolean steering(Mob mob) {
        var episode = EPISODES.get(mob.getUUID());
        return episode != null && episode.state != State.FIGHTING;
    }

    /**
     * 这个人脚下此刻归类人这边派路：在求饶、逃、躲、回岗，在走来的路上，或在撤。这时原版自己的移动一律让开
     * （受惊乱跑、躲敌、闲逛、村民恐慌、巡逻）：不让的话它们会把派好的路换成身边几格的短路，逃的人跑不开，
     * 走来的人在半路打转。还手的不算，脚下交给大脑和原版去打。
     */
    public static boolean led(Mob mob) {
        if (busyFighting(mob)) {
            return false;
        }
        return steering(mob) || HumanoidApproaches.onTheWay(mob) || HumanoidVisitors.withdrawing(mob);
    }

    /**
     * 剧情收场后请这个人自己走回岗位 {@code home}，不当面瞬移（orch 12-16）：沿用挨打后回岗那一套——
     * 两头（人和岗位）都没人看见时当场回到岗位；有人看着就走，走不到且一直有人看着，到上限就地站住交还
     * （{@link Phase#RETURNED}）。走着的时候 {@link #busy} 为真。没挂反应配置的回 false，由剧情先挂上再叫。
     */
    public static boolean walkHome(Mob mob, BlockPos home) {
        var profile = profileOf(mob);
        if (profile.isEmpty()) {
            return false;
        }
        clearTags(mob, HOME_TAG);
        mob.addTag(HOME_TAG + home.asLong());
        var episode = EPISODES.computeIfAbsent(mob.getUUID(), id -> new Episode(mob, profile.get()));
        episode.attacker = null;
        episode.sent = true;
        goHome(episode);
        return true;
    }

    /** 剧情收场时放掉这个人的反应（不动实体）；之后他的去留归剧情。 */
    public static void forget(Mob mob) {
        EPISODES.remove(mob.getUUID());
        release(mob);
        mob.removeTag(AWAY_TAG);
        clearTags(mob, BACK_TAG);
    }

    /**
     * 这一下没掉血（剧情拦下了伤害、人本来就打不伤），但还是算挨了打：照他的配置反应。
     * 真掉了血的不用调，这里自己听伤害事件。
     */
    public static void provoke(Mob mob, LivingEntity attacker) {
        if (mob.level() instanceof ServerLevel level && attacker != mob) {
            hit(mob, attacker, level.damageSources().generic());
        }
    }

    /** 这个人挂的配置。 */
    public static Optional<Profile> profileOf(Mob mob) {
        return tagValue(mob, PROFILE_TAG).map(PROFILES::get);
    }

    static void register() {
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, base, taken, blocked) -> {
            if (taken > 0 && entity instanceof Mob mob && entity.level() instanceof ServerLevel
                    && source.getEntity() instanceof LivingEntity attacker && attacker != mob) {
                hit(mob, attacker, source);
            }
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            EPISODES.remove(entity.getUUID());
            SHOWING.remove(entity.getUUID());
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob mob && mob.entityTags().contains(AWAY_TAG)
                    && !EPISODES.containsKey(mob.getUUID())) {
                // 没跑完、没打完就卸载了：当作已经躲好，下一步再照岗位处理（加载回调里不改 AI）。
                profileOf(mob).ifPresent(profile -> {
                    var episode = new Episode(mob, profile);
                    episode.state = State.HIDING;
                    EPISODES.put(mob.getUUID(), episode);
                });
            }
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            SHOWING.remove(entity.getUUID());
            if (entity.isRemoved() && entity.getRemovalReason() != null
                    && entity.getRemovalReason().shouldDestroy()) {
                EPISODES.remove(entity.getUUID());
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(HumanoidReactions::tick);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            EPISODES.clear();
            SHOWING.clear();
        });
    }

    // ---- 挨打 ----

    static void hit(Mob mob, LivingEntity attacker, DamageSource source) {
        var profile = profileOf(mob);
        if (profile.isEmpty() || !mob.isAlive()) {
            return;
        }
        if (HumanoidVisitors.withdrawing(mob)) {
            // 已经在走远的人（剧情收了场、被送走）不停下来求饶；走着又挨了打就跑起来，不许边挨打边踱步（orch 12-20）。
            // 人正走着，撒腿就是反应，不再盖一段站着惊慌的剪辑。
            if (CrisisRaiders.startle(mob)) {
                mob.setPose(Pose.STANDING);
            }
            return;
        }
        if (!EPISODES.containsKey(mob.getUUID()) && mob.getTarget() == attacker && !mob.isNoAi()) {
            // 剧情自己的比试、开打已经在打这个人：不另起反应。
            return;
        }
        if (STRUCK.invoker().struck(mob, attacker, source)) {
            return;
        }
        alarm(mob, attacker);
        HumanoidApproaches.interrupt(mob);
        react(mob, profile.get(), attacker);
    }

    private static void react(Mob mob, Profile profile, LivingEntity attacker) {
        var episode = EPISODES.computeIfAbsent(mob.getUUID(), id -> new Episode(mob, profile));
        episode.mob = mob;
        episode.attacker = attacker.getUUID();
        episode.quiet = 0;
        mob.addTag(AWAY_TAG);
        clearTags(mob, BACK_TAG);
        switch (profile.kind()) {
            case FIGHT -> {
                if (profile.fleeBelow() > 0 && mob.getHealth() < mob.getMaxHealth() * profile.fleeBelow()) {
                    flee(episode, attacker);
                } else if (episode.state != State.FIGHTING) {
                    fight(episode, attacker);
                }
            }
            case FLEE -> flee(episode, attacker);
            case PLEAD -> plead(episode, attacker);
            case PLEAD_THEN_FLEE, GUARD_PLEAD -> {
                if (episode.pleaded || episode.state == State.FLEEING) {
                    flee(episode, attacker);
                } else {
                    plead(episode, attacker);
                }
            }
        }
    }

    /** 同伙挨打：还手的同伙、附近看场子的过来打那个动手的人；不会武的同伙跟着惊。 */
    private static void alarm(Mob victim, LivingEntity attacker) {
        var side = tagValue(victim, SIDE_TAG);
        var level = (ServerLevel) victim.level();
        var around = victim.getBoundingBox().inflate(HELP_RADIUS);
        for (Mob other : level.getEntitiesOfClass(Mob.class, around, other -> other != victim && other.isAlive()
                && other != attacker)) {
            var profile = profileOf(other);
            if (profile.isEmpty() || busyFighting(other)) {
                continue;
            }
            boolean ally = side.isPresent() && side.equals(tagValue(other, SIDE_TAG));
            if (profile.get().kind() == Kind.FIGHT && (ally || profile.get().guard())) {
                if (!STRUCK.invoker().struck(other, attacker, level.damageSources().generic())) {
                    other.addTag(AWAY_TAG);
                    HumanoidApproaches.interrupt(other);
                    var episode = EPISODES.computeIfAbsent(other.getUUID(), id -> new Episode(other, profile.get()));
                    episode.mob = other;
                    episode.attacker = attacker.getUUID();
                    fight(episode, attacker);
                }
            } else if (ally && profile.get().kind() == Kind.FLEE && !EPISODES.containsKey(other.getUUID())) {
                other.addTag(AWAY_TAG);
                HumanoidApproaches.interrupt(other);
                var episode = new Episode(other, profile.get());
                episode.attacker = attacker.getUUID();
                EPISODES.put(other.getUUID(), episode);
                flee(episode, attacker);
            }
        }
        // 村子里的铁傀儡照原版护村民；剧情的人不是村子的村民时也让近处的傀儡管一管。
        if (attacker instanceof Player) {
            for (IronGolem golem : level.getEntitiesOfClass(IronGolem.class, around, golem -> golem.getTarget() == null)) {
                golem.setTarget(attacker);
            }
        }
    }

    private static boolean busyFighting(Mob mob) {
        var episode = EPISODES.get(mob.getUUID());
        return episode != null && episode.state == State.FIGHTING;
    }

    private static void fight(Episode episode, LivingEntity attacker) {
        var mob = episode.mob;
        episode.state = State.FIGHTING;
        episode.since = 0;
        episode.starting = false;
        mob.setPose(Pose.STANDING);
        if (mob.getMainHandItem().isEmpty()) {
            play(mob, CLIP_DRAW_BARE, false /* held */);
        } else {
            tagValue(mob, RAISE_TAG).ifPresentOrElse(clip -> play(mob, clip, false /* held */), () -> release(mob));
        }
        shout(episode, attacker, "fight", FIGHT_LINES);
        engage(mob, attacker);
        CHANGED.invoker().changed(mob, Phase.FIGHTING, attacker);
    }

    private static void flee(Episode episode, LivingEntity attacker) {
        var mob = episode.mob;
        boolean fresh = episode.state != State.FLEEING;
        boolean kneeling = episode.state == State.PLEADING && episode.profile.kind() != Kind.GUARD_PLEAD;
        // 打着、走着的人撒腿就跑；站着、跪着的先惊一下、爬起来。
        boolean standing = episode.state == State.PLEADING
                || (episode.state == null || episode.state == State.HIDING) && mob.getNavigation().isDone();
        episode.state = State.FLEEING;
        if (fresh) {
            episode.since = 0;
            episode.quiet = 0;
            mob.setPose(Pose.STANDING);
            mob.setTarget(null);
            episode.starting = standing && play(mob, kneeling ? CLIP_PLEAD_RISE : CLIP_PANIC, false /* held */) > 0;
            if (episode.starting) {
                HumanoidVisitors.halt(mob);
            }
            shout(episode, attacker, "flee", FLEE_LINES);
            CHANGED.invoker().changed(mob, Phase.FLEEING, attacker);
            if (episode.starting) {
                return;
            }
        }
        // 惊着、爬着又挨了一下：不等剪辑播完，当场跑。
        episode.starting = false;
        release(mob);
        run(mob, attacker);
    }

    private static void plead(Episode episode, LivingEntity attacker) {
        var mob = episode.mob;
        episode.state = State.PLEADING;
        episode.pleaded = true;
        episode.since = 0;
        mob.setTarget(null);
        HumanoidVisitors.halt(mob);
        HumanoidApproaches.face(mob, attacker);
        int length = play(mob, episode.profile.kind() == Kind.GUARD_PLEAD ? CLIP_GUARD_PLEAD : CLIP_PLEAD,
                true /* held */);
        episode.pleadFor = Math.max(PLEAD_TICKS, length + PLEAD_LINGER);
        episode.lastShout = Integer.MIN_VALUE / 2;
        shout(episode, attacker, "plead", PLEAD_LINES);
        CHANGED.invoker().changed(mob, Phase.PLEADING, attacker);
    }

    // ---- 逐步 ----

    private static void tick(MinecraftServer server) {
        endClips(server.getTickCount());
        if (server.getTickCount() % STEP != 0) {
            return;
        }
        for (var entry : List.copyOf(EPISODES.entrySet())) {
            var episode = entry.getValue();
            var mob = episode.mob;
            if (mob.isRemoved() || !mob.isAlive()) {
                continue;
            }
            episode.since += STEP;
            var level = (ServerLevel) mob.level();
            LivingEntity threat = threat(episode);
            switch (episode.state) {
                case PLEADING -> stepPlead(episode, threat);
                case FLEEING -> stepFlee(episode, threat);
                case FIGHTING -> stepFight(episode, threat);
                case HIDING -> stepHide(episode, level);
                case RETURNING -> stepReturn(episode, level);
            }
        }
    }

    /** 打他的人此刻还在不在跟前这个世界；不在、死了、旁观的为空。 */
    private static LivingEntity threat(Episode episode) {
        var level = (ServerLevel) episode.mob.level();
        return episode.attacker != null && level.getEntity(episode.attacker) instanceof LivingEntity living
                && living.isAlive() && !(living instanceof Player player && player.isSpectator()) ? living : null;
    }

    /** 播完的剪辑叫停，露出底下的跑步和架势；惊完、爬起来的人这一刻撒腿。 */
    private static void endClips(long now) {
        for (Showing showing : List.copyOf(SHOWING.values())) {
            if (now < showing.until()) {
                continue;
            }
            var mob = showing.mob();
            release(mob);
            var episode = EPISODES.get(mob.getUUID());
            if (episode != null && episode.starting) {
                episode.starting = false;
                var threat = threat(episode);
                if (episode.state == State.FLEEING && threat != null) {
                    run(mob, threat);
                }
            }
        }
    }

    private static void stepPlead(Episode episode, LivingEntity threat) {
        var mob = episode.mob;
        if (threat == null || mob.distanceTo(threat) > HEARING) {
            settle(episode);
            return;
        }
        HumanoidApproaches.face(mob, threat);
        if (episode.since >= episode.pleadFor && episode.profile.kind() == Kind.PLEAD) {
            // 只求饶的人：对方不走就隔一阵再求一句。
            shout(episode, threat, "plead", PLEAD_LINES);
        } else if (episode.since >= episode.pleadFor) {
            // 求过了、没再挨打：人还站在跟前就趁机跑。
            flee(episode, threat);
        }
    }

    private static void stepFlee(Episode episode, LivingEntity threat) {
        var mob = episode.mob;
        if (episode.starting) {
            return;
        }
        if (threat == null) {
            hide(episode);
            return;
        }
        double distance = mob.distanceTo(threat);
        if (distance >= FLEE_FAR) {
            // 先判远近再看视线：打他的人可能已传送到几千格外。
            hide(episode);
            return;
        }
        if (distance >= SAFE && !sees(threat, mob)) {
            episode.quiet += STEP;
        } else {
            episode.quiet = 0;
        }
        if (episode.quiet >= SAFE_TICKS || episode.since >= FLEE_LIMIT && distance >= SAFE_MIN) {
            hide(episode);
            return;
        }
        if (mob.getNavigation().isDone() || episode.since % 20 == 0) {
            run(mob, threat);
        }
        CrisisRetreats.pushDoor(mob);
        if (distance < HEARING) {
            shout(episode, threat, "help", HELP_LINES);
        }
    }

    private static void stepFight(Episode episode, LivingEntity threat) {
        var mob = episode.mob;
        if (threat == null) {
            calm(episode);
            return;
        }
        if (episode.profile.fleeBelow() > 0 && mob.getHealth() < mob.getMaxHealth() * episode.profile.fleeBelow()) {
            flee(episode, threat);
            return;
        }
        if (mob.distanceTo(threat) > FIGHT_LEASH || !mob.hasLineOfSight(threat)) {
            episode.quiet += STEP;
        } else {
            episode.quiet = 0;
        }
        if (episode.quiet >= LOST_TICKS) {
            calm(episode);
            return;
        }
        engage(mob, threat);
    }

    private static void stepHide(Episode episode, ServerLevel level) {
        var mob = episode.mob;
        var back = tagValue(mob, BACK_TAG).map(Long::parseLong);
        if (back.isEmpty()) {
            hide(episode);
            return;
        }
        if (level.getServer().overworld().getGameTime() >= back.get()) {
            goHome(episode);
        }
    }

    private static void stepReturn(Episode episode, ServerLevel level) {
        var mob = episode.mob;
        var home = home(mob);
        if (home.isEmpty()) {
            settle(episode);
            return;
        }
        var target = Vec3.atBottomCenterOf(home.get());
        if (mob.position().distanceTo(target) <= ARRIVED) {
            if (level.noCollision(mob, mob.getBoundingBox().move(target.subtract(mob.position())))) {
                mob.setPos(target);
            }
            settle(episode);
            CHANGED.invoker().changed(mob, Phase.RETURNED, null);
            return;
        }
        if ((episode.since >= RETURN_LIMIT || episode.sent) && HumanoidApproaches.unwatched(level, mob.position(), SAFE)
                && HumanoidApproaches.unwatched(level, target, SAFE)) {
            // 走不回去（剧情叫回的不必先走满时限）：两头都没人看见时直接回到岗位。
            mob.teleportTo(target.x, target.y, target.z);
            return;
        }
        if (episode.since >= RETURN_LIMIT * 2) {
            // 一直有人看着、又走不回去：不许永远等（orch 12-16），就地站住交还剧情，不当面瞬移。
            LOGGER.info("{} 回岗走不到，就地交还：离岗位 {} 格，导航 {}", mob.getUUID(),
                    String.format("%.1f", mob.position().distanceTo(target)), mob.getNavigation().isDone() ? "已停" : "在走");
            settle(episode);
            CHANGED.invoker().changed(mob, Phase.RETURNED, null);
            return;
        }
        double away = mob.position().distanceTo(target);
        boolean stuck = false;
        if (episode.since - episode.checked >= STUCK_TICKS) {
            // 导航说在走、人却没挪近（寻路卡住或被大脑改了路）：另找一段。
            stuck = away > episode.nearest - 0.5 && away > LAST_STRETCH;
            episode.nearest = Math.min(episode.nearest, away);
            episode.checked = episode.since;
        }
        if (mob.getNavigation().isDone() || stuck) {
            if (away <= LAST_STRETCH) {
                // 寻路在格子边上就算到了，差这最后一两步：照直走过去。
                mob.getMoveControl().setWantedPosition(target.x, target.y, target.z, returnPace(mob));
            } else {
                walk(mob, leg(mob, target), returnPace(mob), 0);
            }
        }
        if (episode.since > 0 && episode.since % RETURN_REPORT == 0) {
            LOGGER.info("{} 回岗中：第 {} 刻，离岗位 {} 格，导航 {}", mob.getUUID(), episode.since,
                    String.format("%.1f", mob.position().distanceTo(target)), mob.getNavigation().isDone() ? "已停" : "在走");
        }
    }

    // ---- 收场 ----

    /** 跑远躲好了：有岗位的记下回来的时刻、原地站住；一次性的走远消失。 */
    private static void hide(Episode episode) {
        var mob = episode.mob;
        var attacker = episode.attacker == null ? null
                : ((ServerLevel) mob.level()).getEntity(episode.attacker) instanceof LivingEntity living ? living : null;
        if (home(mob).isPresent() && episode.profile.returnAfterTicks() > 0) {
            episode.state = State.HIDING;
            episode.since = 0;
            clearTags(mob, BACK_TAG);
            long now = ((ServerLevel) mob.level()).getServer().overworld().getGameTime();
            mob.addTag(BACK_TAG + (now + episode.profile.returnAfterTicks()));
            mob.setTarget(null);
            HumanoidVisitors.halt(mob);
            CHANGED.invoker().changed(mob, Phase.HIDDEN, attacker);
            return;
        }
        EPISODES.remove(mob.getUUID());
        mob.removeTag(AWAY_TAG);
        CHANGED.invoker().changed(mob, Phase.GONE, attacker);
        if (!mob.isRemoved()) {
            // 剧情没在 GONE 里收走他：照来客撤走，走远、没人看见才消失。
            HumanoidVisitors.flee(mob, episode.attacker == null ? mob.getUUID() : episode.attacker);
        }
    }

    /** 还手的人收手：有岗位的走回去，没岗位的就地站住交还剧情。 */
    private static void calm(Episode episode) {
        var mob = episode.mob;
        mob.setTarget(null);
        clearOpponent(mob);
        if (home(mob).isPresent()) {
            goHome(episode);
        } else {
            settle(episode);
            CHANGED.invoker().changed(mob, Phase.RETURNED, null);
        }
    }

    private static void goHome(Episode episode) {
        var mob = episode.mob;
        clearTags(mob, BACK_TAG);
        release(mob);
        episode.starting = false;
        episode.state = State.RETURNING;
        episode.since = 0;
        episode.nearest = Double.MAX_VALUE;
        episode.checked = 0;
        mob.setNoAi(false /* noAi */);
        mob.setPose(Pose.STANDING);
        home(mob).ifPresent(home -> walk(mob, leg(mob, Vec3.atBottomCenterOf(home)), returnPace(mob), 0));
    }

    private static double returnPace(Mob mob) {
        return RETURN_PACE * HumanoidVisitors.villagerShare(mob);
    }

    /** 回岗路上的下一段：近了直接走岗位，远了先朝岗位走一段地面上够得着的点。 */
    private static Vec3 leg(Mob mob, Vec3 home) {
        if (mob.position().distanceTo(home) <= LEG) {
            return home;
        }
        if (mob instanceof PathfinderMob walker) {
            var spot = LandRandomPos.getPosTowards(walker, LEG, 7, home);
            if (spot != null && spot.distanceTo(home) < mob.position().distanceTo(home)) {
                return spot;
            }
        }
        return mob.position().add(home.subtract(mob.position()).multiply(1, 0, 1).normalize().scale(LEG));
    }

    /** 站定、关 AI，交还剧情。 */
    private static void settle(Episode episode) {
        var mob = episode.mob;
        EPISODES.remove(mob.getUUID());
        release(mob);
        mob.removeTag(AWAY_TAG);
        clearTags(mob, BACK_TAG);
        mob.setTarget(null);
        var attacker = threat(episode);
        if (attacker != null) {
            // 事情过去了，账也了了。村民脑子里那笔受击记忆，打人的不走出 6 格原版就一直留着：不清的话剧情一放手，
            // 他又认这个人作对手，原版大脑从此不跑，人贴着对方站住不动。
            HumanoidThreats.forget(mob, attacker);
        }
        if (mob.entityTags().contains(HumanoidVisitors.VISITOR)) {
            HumanoidVisitors.halt(mob);
        }
    }

    // ---- 动作 ----

    private static void engage(Mob mob, LivingEntity opponent) {
        if (mob.entityTags().contains(HumanoidVisitors.VISITOR)) {
            HumanoidVisitors.engage(mob, opponent);
        } else {
            mob.setNoAi(false /* noAi */);
            mob.setTarget(opponent);
            if (!HumanoidReach.holding(mob)) {
                mob.getNavigation().moveTo(opponent, HumanoidRunning.pace(mob));
            }
        }
    }

    private static void clearOpponent(Mob mob) {
        mob.entityTags().stream().filter(tag -> tag.startsWith("meridian_humanoid.opponent.")).toList()
                .forEach(mob::removeTag);
    }

    /** 背离打他的人跑：先找那一侧的人堆（村民多的地方），再找那一侧的门（往屋里躲），都没有就往远处空地跑。 */
    private static void run(Mob mob, LivingEntity threat) {
        mob.setNoAi(false /* noAi */);
        mob.setTarget(null);
        var away = mob.position().subtract(threat.position()).multiply(1, 0, 1);
        if (away.lengthSqr() < 1.0E-4) {
            away = Vec3.directionFromRotation(0, mob.getYRot());
        }
        var direction = away.normalize();
        var target = refuge(mob, threat, direction);
        walk(mob, target, HumanoidVisitors.fleePace(mob), 1);
    }

    /**
     * 村民这类靠大脑走路的，同时写走路记忆，免得原版的走路任务把导航改回去。{@code closeEnough} 是大脑按曼哈顿距离
     * 算到了的格数：走回岗位要正好那一格（差一格就够不着 {@link #ARRIVED}），逃跑差一格无所谓。
     */
    private static void walk(Mob mob, Vec3 target, double pace, int closeEnough) {
        if (mob.getBrain().checkMemory(MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED)) {
            mob.getBrain().setMemory(MemoryModuleType.WALK_TARGET,
                    new WalkTarget(target, (float) pace, closeEnough));
        }
        mob.getNavigation().moveTo(target.x, target.y, target.z, pace);
    }

    private static Vec3 refuge(Mob mob, LivingEntity threat, Vec3 direction) {
        var level = (ServerLevel) mob.level();
        var crowd = level.getEntitiesOfClass(AbstractVillager.class, mob.getBoundingBox().inflate(CROWD_RADIUS),
                other -> other != mob && other.isAlive() && !HumanoidReactions.busy(other)).stream()
                .filter(other -> other.position().subtract(mob.position()).normalize().dot(direction) > 0.3)
                .max(Comparator.comparingInt(other -> level.getEntitiesOfClass(AbstractVillager.class,
                        other.getBoundingBox().inflate(6)).size()));
        if (crowd.isPresent() && crowd.get().distanceTo(threat) > mob.distanceTo(threat)) {
            return crowd.get().position();
        }
        var door = door(level, mob.blockPosition(), direction);
        if (door.isPresent()) {
            return Vec3.atBottomCenterOf(door.get());
        }
        if (mob instanceof PathfinderMob walker) {
            // 原版取的点在背离方向左右九十度里随机，远近也随机：只取一次会横着跑、跑两步就停，多取几次挑离他最远的。
            Vec3 best = null;
            for (int i = 0; i < AWAY_TRIES; i++) {
                var spot = LandRandomPos.getPosAway(walker, 16, 7, threat.position());
                if (spot != null && (best == null
                        || spot.distanceToSqr(threat.position()) > best.distanceToSqr(threat.position()))) {
                    best = spot;
                }
            }
            if (best != null) {
                return best;
            }
        }
        return mob.position().add(direction.scale(16));
    }

    private static Optional<BlockPos> door(ServerLevel level, BlockPos from, Vec3 direction) {
        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(from.offset(-12, -3, -12), from.offset(12, 3, 12))) {
            if (level.getBlockState(pos).is(BlockTags.WOODEN_DOORS)
                    && Vec3.atCenterOf(pos).subtract(Vec3.atCenterOf(from)).normalize().dot(direction) > 0.3) {
                found.add(pos.immutable());
            }
        }
        return found.stream().min(Comparator.comparingDouble(pos -> pos.distSqr(from)));
    }

    /**
     * 播一段反应，回它要播几刻（没有这段剪辑回 0、不播）。剪辑按利索成人原速做；体弱、疲惫、腿上带伤的按
     * {@link HumanoidReactionTempo} 往慢里播，时长从剪辑读。{@code held} 的播完停在末帧（跪着求），别的播完就收。
     */
    private static int play(Mob mob, String clip, boolean held) {
        String shown = skeleton(mob, clip);
        var length = MobClipIndex.ticks(shown);
        if (length.isEmpty()) {
            release(mob);
            return 0;
        }
        float rate = HumanoidReactionTempo.rate(mob);
        int ticks = (int) Math.ceil(length.getAsInt() / rate);
        var clips = new ArrayList<String>();
        var before = SHOWING.get(mob.getUUID());
        if (before != null) {
            clips.addAll(before.clips());
        }
        if (!held || !clips.contains(shown)) {
            // 已经跪着的人再挨打接着跪，不从站姿重来。
            MobAnimationServer.playFrom(mob, shown, mob.level().getGameTime(), rate);
        }
        clips.remove(shown);
        clips.add(shown);
        SHOWING.put(mob.getUUID(), new Showing(mob, List.copyOf(clips),
                held ? Long.MAX_VALUE : mob.level().getServer().getTickCount() + ticks));
        return ticks;
    }

    /** 收掉这个人身上的反应剪辑。 */
    private static void release(Mob mob) {
        var showing = SHOWING.remove(mob.getUUID());
        if (showing != null && !mob.isRemoved()) {
            showing.clips().forEach(clip -> MobAnimationServer.stop(mob, clip));
        }
    }

    /** 村民几何的人播袍服版，换了玩家骨架的和别的播玩家版（同 PA-Mobs 待机的选法）。 */
    static String skeleton(Mob mob, String clip) {
        boolean robed = !mob.entityTags().contains(MobIdlePoses.PLAYER_SKELETON_TAG)
                && (mob instanceof AbstractVillager || mob instanceof Witch || mob instanceof AbstractIllager);
        return robed ? clip + ROBED : clip;
    }

    private static void shout(Episode episode, LivingEntity threat, String part, int count) {
        var mob = episode.mob;
        if (mob.tickCount - episode.lastShout < SHOUT_EVERY) {
            return;
        }
        episode.lastShout = mob.tickCount;
        String prefix = episode.profile.lines() == null ? DEFAULT_LINES : episode.profile.lines();
        var line = Component.translatable(prefix + "." + part + "." + (episode.shouts++ % count + 1));
        for (ServerPlayer player : ((ServerLevel) mob.level()).players()) {
            if (!player.isSpectator() && player.distanceTo(mob) <= HEARING) {
                HumanoidSpeech.SPOKE.invoker().spoke(mob, player, line);
            }
        }
    }

    /** 打他的人看不看得见他。太远、中间有区块没加载的算看不见：射线碰到没加载的区块会当场生成，把主线程卡住。 */
    private static boolean sees(LivingEntity viewer, Mob mob) {
        var eye = viewer.getEyePosition();
        var point = mob.getEyePosition();
        if (eye.distanceTo(point) > FLEE_FAR
                || !viewer.level().hasChunksAt(BlockPos.containing(eye), BlockPos.containing(point))) {
            return false;
        }
        var sight = new ClipContext(eye, point, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer);
        return viewer.level().clip(sight).getType() == HitResult.Type.MISS;
    }

    // ---- 标签 ----

    private static Optional<BlockPos> home(Mob mob) {
        return tagValue(mob, HOME_TAG).map(Long::parseLong).map(BlockPos::of);
    }

    private static Optional<String> tagValue(Mob mob, String prefix) {
        for (String tag : mob.entityTags()) {
            if (tag.startsWith(prefix)) {
                return Optional.of(tag.substring(prefix.length()));
            }
        }
        return Optional.empty();
    }

    private static void clearTags(Mob mob, String prefix) {
        mob.entityTags().stream().filter(tag -> tag.startsWith(prefix)).toList().forEach(mob::removeTag);
    }
}
