package dev.kizuna.meridian.humanoid.fabric;

import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.check;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.run;
import static dev.kizuna.meridian.humanoid.fabric.CrisisGameTests.waitUntil;

import dev.kizuna.playeranimation.mobs.MobAnimationServer;
import dev.kizuna.playeranimation.mobs.MobIdlePoses;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * 剧情人物挨打的反应（用户 12-15：「要么会逃遁要么会反击，不能一直站着等玩家打死，也不能直接刷新到玩家面前」）：
 * 挨一下就动起来（逃的跑开并喊、还手的盯上打他的人、求饶的先停下求、再打就跑），同伙来帮，躲够了走回岗位；
 * 指定站位的来客不在玩家眼前冒出来，送走时有人看着就走远再消失。
 */
public final class HumanoidReactionsGameTest {
    private static final int TIMEOUT = 2000;
    private static final int APART = -20480;
    private static final int LANE = 512;
    private static final int CHUNKS = 4;
    /** 走到站位那几条的场地号（空着的）。 */
    private static final int SPOT_LANE = 15;
    /** 这么短的时限，从 24 格外怎么也走不到。 */
    private static final int GIVE_UP_TICKS = 60;
    /** 挨打以后几刻内要动起来。 */
    private static final int REACT_TICKS = 40;
    private static final double FLED = 4;

    private static final String FLEE = "meridian_humanoid_test:flee";
    private static final String FIGHT = "meridian_humanoid_test:fight";
    private static final String PLEAD_THEN_FLEE = "meridian_humanoid_test:plead_then_flee";
    private static final String PLEAD = "meridian_humanoid_test:plead";
    private static final String GUARD_PLEAD = "meridian_humanoid_test:guard_plead";
    private static final String KEEPER = "meridian_humanoid_test:keeper";
    /** 说过的话：说话人 → 翻译键。 */
    private static final Map<UUID, List<String>> SAID = new HashMap<>();
    private static final Map<UUID, List<HumanoidReactions.Phase>> PHASES = new HashMap<>();
    private static final Map<UUID, List<long[]>> FORCED = new HashMap<>();

    static {
        HumanoidReactions.define(FLEE, new HumanoidReactions.Profile(HumanoidReactions.Kind.FLEE, null, 0, 0, false));
        HumanoidReactions.define(FIGHT, new HumanoidReactions.Profile(HumanoidReactions.Kind.FIGHT, null, 0, 0, false));
        HumanoidReactions.define(PLEAD_THEN_FLEE,
                new HumanoidReactions.Profile(HumanoidReactions.Kind.PLEAD_THEN_FLEE, null, 0, 0, false));
        HumanoidReactions.define(PLEAD, new HumanoidReactions.Profile(HumanoidReactions.Kind.PLEAD, null, 0, 0, false));
        HumanoidReactions.define(GUARD_PLEAD,
                new HumanoidReactions.Profile(HumanoidReactions.Kind.GUARD_PLEAD, null, 0, 0, false));
        HumanoidReactions.define(KEEPER, new HumanoidReactions.Profile(HumanoidReactions.Kind.FLEE, null, 40, 0, false));
        HumanoidSpeech.SPOKE.register((speaker, addressee, line) -> {
            if (line.getContents() instanceof TranslatableContents text) {
                SAID.computeIfAbsent(speaker.getUUID(), id -> new ArrayList<>()).add(text.getKey());
            }
        });
        HumanoidReactions.CHANGED.register((mob, phase, attacker) ->
                PHASES.computeIfAbsent(mob.getUUID(), id -> new ArrayList<>()).add(phase));
    }

    @GameTest(maxTicks = TIMEOUT)
    public void fleerRunsAwayAndCriesForHelp(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 0);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), FLEE, "a", null);
        double before = guest.distanceTo(player);
        strike(player, guest);
        check(context, clips(guest).contains("gesture_react_panic_robed"), "村民挨打没播袍服版的惊慌：" + clips(guest));
        ranClear(context, player, guest, before, () -> {
            check(context, HumanoidReactions.busy(guest), "挨打以后没动起来");
            check(context, said(guest, ".flee."), "跑的时候没喊：" + SAID.get(guest.getUUID()));
            check(context, phases(guest).contains(HumanoidReactions.Phase.FLEEING), "没发开始逃的事件");
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void fighterStrikesBack(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 1);
        Mob guest = guest(context, player, EntityTypes.VINDICATOR, ahead(player, 3), FIGHT, "a", null);
        guest.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        strike(player, guest);
        check(context, clips(guest).contains("gesture_react_draw_bare_robed"), "空手还手没播起势：" + clips(guest));
        context.runAfterDelay(REACT_TICKS, () -> {
            check(context, guest.getTarget() == player && !guest.isNoAi(), "挨打以后没盯上打他的人："
                    + guest.getTarget());
            check(context, said(guest, ".fight."), "还手时没撂话");
            check(context, clips(guest).isEmpty(), "还手的起势播完没收：" + clips(guest));
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void armedFighterDoesNotDrawAgain(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 17);
        Mob guest = guest(context, player, EntityTypes.VINDICATOR, ahead(player, 3), FIGHT, "a", null);
        guest.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
        strike(player, guest);
        check(context, clips(guest).isEmpty(), "兵器已在手还去抽：" + clips(guest));
        check(context, guest.getTarget() == player, "没还手：" + guest.getTarget());
        finish(context, fixture, guest);
    }

    /** 提着兵器、有自己起架剪辑的人：转敌对播一遍，播完收掉。 */
    @GameTest(maxTicks = TIMEOUT)
    public void armedFighterRaisesOnce(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 19);
        Mob guest = guest(context, player, EntityTypes.VINDICATOR, ahead(player, 3), FIGHT, "a", null);
        guest.addTag(MobIdlePoses.PLAYER_SKELETON_TAG);
        guest.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
        HumanoidReactions.raises(guest, "gesture_react_hunter_raise");
        strike(player, guest);
        check(context, clips(guest).equals(List.of("gesture_react_hunter_raise")), "没播自己的起架：" + clips(guest));
        check(context, guest.getTarget() == player, "没还手：" + guest.getTarget());
        context.runAfterDelay(REACT_TICKS, () -> {
            check(context, clips(guest).isEmpty(), "起架播完没收：" + clips(guest));
            finish(context, fixture, guest);
        });
    }

    /** 惊慌还没播完又挨一下：这么多刻内要已经跑开。 */
    private static final int SECOND_BLOW = 4;

    @GameTest(maxTicks = TIMEOUT)
    public void struckWhileStartledRunsAtOnce(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 18);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), FLEE, "a", null);
        strike(player, guest);
        check(context, guest.isNoAi(), "惊慌那一下脚下没站住，会滑行");
        context.runAfterDelay(SECOND_BLOW, () -> {
            strike(player, guest);
            check(context, !guest.isNoAi() && clips(guest).isEmpty(), "惊着又挨打还站着：" + clips(guest));
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void pleaderBegsFirstThenRunsWhenHitAgain(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 2);
        Mob guest = guest(context, player, EntityTypes.WANDERING_TRADER, ahead(player, 3), PLEAD_THEN_FLEE, "a",
                null);
        strike(player, guest);
        context.runAfterDelay(REACT_TICKS / 2, () -> {
            check(context, HumanoidReactions.busy(guest) && guest.isNoAi(), "头一下没停下求饶");
            check(context, said(guest, ".plead."), "求饶没开口");
            check(context, clips(guest).contains("gesture_react_plead_robed"), "求饶没跪着：" + clips(guest));
            double before = guest.distanceTo(player);
            strike(player, guest);
            check(context, clips(guest).contains("gesture_react_plead_rise_robed"), "跪着的没爬起来：" + clips(guest));
            ranClear(context, player, guest, before, () -> finish(context, fixture, guest));
        });
    }

    /** 同时求饶再逃的人数，各占一条场地。 */
    private static final int RUNNERS = 8;
    private static final int RUNNER_LANE = 22;

    private static final int GUARD_LANE = 32;
    /** 同 HumanoidArmGuardGameTest：这一掷约 0.099，见到近身威胁必定起守。 */
    private static final long GUARD_ROLL = 4112;

    /** 同时逃的人数：往哪边逃是随机挑的，多放几个，转身快慢不一也抓得到。 */
    private static final int GUARDS = 4;

    /**
     * 逃的人脚下归类人派路：玩家堵在面前挥拳，也不许停下来架格挡（架着只剩四成速、脸还被扳回来，会在原地来回摆）。
     * 用真炁档：反应只要 150 毫秒，转身之间就架上了；凡人要 400 毫秒，不容易抓到。
     */
    @GameTest(maxTicks = TIMEOUT)
    public void fleerNeverStopsToGuard(GameTestHelper context) {
        var left = new int[] {GUARDS};
        for (int i = 0; i < GUARDS; i++) {
            var fixture = CrisisTestPlayer.create(context);
            var player = fixture.player();
            stand(context, player, GUARD_LANE + i);
            long key = player.getUUID().getLeastSignificantBits();
            long mix = dev.kizuna.meridian.humanoid.server.HumanoidBodyGenerator.seedFor(context.getLevel().getSeed(),
                    new UUID(0, key));
            Mob guest = guest(context, new UUID(mix ^ GUARD_ROLL, key), EntityTypes.WANDERING_TRADER,
                    dev.kizuna.meridian.humanoid.server.HumanoidTier.TRUE_QI, ahead(player, 2), FLEE, "a", null);
            strike(player, guest);
            headedOff(context, player, guest, 1, () -> {
                check(context, HumanoidBrain.guard(guest).requests() == 0, "逃着逃着架了格挡");
                clear(context, fixture, guest);
                if (--left[0] == 0) {
                    context.succeed();
                }
            });
        }
    }

    /** 背对着玩家跑的本来就不起守，光跟在后头打抓不到毛病：玩家每刻都堵到面前两格挥拳，威胁一直在。 */
    private static void headedOff(GameTestHelper context, ServerPlayer player, Mob guest, int tick, Runnable then) {
        context.runAfterDelay(1, () -> {
            check(context, !HumanoidTechniqueHost.castingGuard(guest), "第 " + tick + " 刻架起了格挡");
            Vec3 front = guest.position().add(Vec3.directionFromRotation(0, guest.getYRot()).scale(2));
            player.snapTo(front.x, guest.getY(), front.z, guest.getYRot() + 180, 0);
            player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            if (tick == STARTED) {
                check(context, HumanoidReactions.steering(guest) && !guest.isNoAi(), "没撒腿跑，守势无从看起");
            }
            if (tick < STARTED + REACT_TICKS) {
                headedOff(context, player, guest, tick + 1, then);
                return;
            }
            then.run();
        });
    }

    /** 往哪边逃是随机挑的，只放一个人碰不碰得上坏路全凭运气：八个商人同一刻挨第二下，个个都得跑开。 */
    @GameTest(maxTicks = TIMEOUT)
    public void everyPleaderRunsClear(GameTestHelper context) {
        var left = new int[] {RUNNERS};
        for (int i = 0; i < RUNNERS; i++) {
            var fixture = CrisisTestPlayer.create(context);
            var player = fixture.player();
            stand(context, player, RUNNER_LANE + i);
            Mob guest = guest(context, player, EntityTypes.WANDERING_TRADER, ahead(player, 3), PLEAD_THEN_FLEE, "a",
                    null);
            strike(player, guest);
            context.runAfterDelay(REACT_TICKS / 2, () -> {
                double before = guest.distanceTo(player);
                strike(player, guest);
                ranClear(context, player, guest, before, () -> {
                    clear(context, fixture, guest);
                    if (--left[0] == 0) {
                        context.succeed();
                    }
                });
            });
        }
    }

    /** 惊慌 18 刻、起身 16 刻，体弱腿伤的最慢按 0.6 倍播：最迟这一刻要播完、撒腿。 */
    private static final int STARTED = (int) Math.ceil(18 / HumanoidReactionTempo.SLOWEST) + 1;
    /** 撒腿以后再过 {@link #REACT_TICKS} 要比挨打时远这么多：被原版受惊乱走抢了脚的（5 格内、半速）到不了。 */
    private static final double CLEAR = 2 * FLED;

    /** 先看按时播完起势、撒了腿，再看跑开了；逐刻记位置，红了看得出卡在哪一段。 */
    private static void ranClear(GameTestHelper context, ServerPlayer player, Mob guest, double before, Runnable then) {
        var trace = new StringBuilder("剪辑倍率 " + HumanoidReactionTempo.rate(guest) + "；刻:离玩家");
        follow(context, player, guest, before, then, trace, 1);
    }

    /** 一刻只登记下一刻：在回调里一口气登记几十个，原版正在遍历的任务表会中途扩容，服务端当场崩。 */
    private static void follow(GameTestHelper context, ServerPlayer player, Mob guest, double before, Runnable then,
                               StringBuilder trace, int tick) {
        context.runAfterDelay(1, () -> {
            trace.append(String.format(" %d:%.1f%s", tick, guest.distanceTo(player),
                    guest.isNoAi() ? "站" : guest.getNavigation().isDone() ? "停" : "")).append(where(guest, player));
            if (tick == STARTED) {
                check(context, !guest.isNoAi() && clips(guest).isEmpty(),
                        "起势到点没播完、没撒腿：" + clips(guest) + "；" + trace);
            }
            if (tick == STARTED + REACT_TICKS - 1) {
                // 早一刻记：几个人一起跑时，头一个没跑开就停下用例，别人的位置也已经在日志里。
                org.slf4j.LoggerFactory.getLogger("meridian_humanoid/reactions").info("逃跑逐刻：{}", trace);
            }
            if (tick < STARTED + REACT_TICKS) {
                follow(context, player, guest, before, then, trace, tick + 1);
                return;
            }
            check(context, guest.distanceTo(player) >= before + CLEAR, "没跑开：原来 " + before + " 格；" + trace);
            then.run();
        });
    }

    /** 相对玩家的位置、这一刻的移动属性和给脚的速度、正朝哪个路点走：原地打转的看得出在绕什么。 */
    private static String where(Mob guest, ServerPlayer player) {
        var path = guest.getNavigation().getPath();
        var node = path == null || path.isDone() ? null : path.getNextNodePos();
        return String.format("(%.2f,%.2f,%.2f 属性%.2f 脚%.2f%s%s%s%s)", guest.getX() - player.getX(),
                guest.getY() - player.getY(), guest.getZ() - player.getZ(),
                guest.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED),
                guest.getSpeed(), guest.onGround() ? "" : " 离地", guest.isUsingItem() ? " 用物" : "",
                HumanoidTechniqueHost.activeCast(guest).map(cast -> " 放着" + cast.getRequest().getTechnique().getId())
                        .orElse(""),
                node == null ? "" : String.format(" →%.1f,%.1f 第%d/%d点", node.getX() + 0.5 - player.getX(),
                        node.getZ() + 0.5 - player.getZ(), path.getNextNodeIndex(), path.getNodeCount()));
    }

    private static final int PACE_LANE = 30;
    private static final int PACE_TICKS = 60;
    /** 两个人的步子差不过这个倍数才算一样快（不折算时商人快一倍）。 */
    private static final double SAME_PACE = 1.25;

    /** 商人的原版移动属性比村民高，走开时不能比村民快一截。 */
    @GameTest(maxTicks = TIMEOUT)
    public void tradersWalkAsFastAsVillagers(GameTestHelper context) {
        samePace(context, PACE_LANE, HumanoidVisitors::withdraw);
    }

    /** 逃命时也一样。 */
    @GameTest(maxTicks = TIMEOUT)
    public void tradersFleeAsFastAsVillagers(GameTestHelper context) {
        samePace(context, PACE_LANE + 1, HumanoidVisitors::flee);
    }

    private static void samePace(GameTestHelper context, int lane, java.util.function.BiConsumer<Mob, UUID> leave) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, lane);
        Mob villager = guest(context, player, EntityTypes.VILLAGER, ahead(player, 4), FLEE, "a", null);
        Mob trader = guest(context, player, EntityTypes.WANDERING_TRADER, ahead(player, -4), FLEE, "a", null);
        leave.accept(villager, player.getUUID());
        leave.accept(trader, player.getUUID());
        stride(context, villager, trader, villager.position(), trader.position(), 0, 0, 1, (slow, fast) -> {
            check(context, slow > 0.05 && fast > 0.05, "有人没走起来：村民 " + slow + "，商人 " + fast);
            check(context, fast <= slow * SAME_PACE && slow <= fast * SAME_PACE,
                    "一步的长短不一样：村民 " + slow + "，商人 " + fast);
            finish(context, fixture, villager, trader);
        });
    }

    /** 逐刻量两人各自最长的一步。 */
    private static void stride(GameTestHelper context, Mob one, Mob other, Vec3 oneAt, Vec3 otherAt, double oneStep,
                               double otherStep, int tick, java.util.function.BiConsumer<Double, Double> then) {
        context.runAfterDelay(1, () -> {
            double a = Math.max(oneStep, one.position().subtract(oneAt).horizontalDistance());
            double b = Math.max(otherStep, other.position().subtract(otherAt).horizontalDistance());
            if (tick >= PACE_TICKS) {
                then.accept(a, b);
            } else {
                stride(context, one, other, one.position(), other.position(), a, b, tick + 1, then);
            }
        });
    }

    /** 走来的路上挨打：这趟不走了，当场照配置反应，不再被领回玩家跟前。 */
    @GameTest(maxTicks = TIMEOUT)
    public void walkerStruckOnTheWayRuns(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 20);
        Mob guest = walker(player, EntityTypes.WANDERING_TRADER, FLEE);
        context.runAfterDelay(REACT_TICKS, () -> {
            double before = guest.distanceTo(player);
            strike(player, guest);
            check(context, !HumanoidApproaches.onTheWay(guest), "挨了打还当他在走来的路上");
            context.runAfterDelay(REACT_TICKS, () -> {
                check(context, guest.distanceTo(player) >= before + FLED,
                        "路上挨打没跑开：原来 " + before + " 格，现在 " + guest.distanceTo(player));
                finish(context, fixture, guest);
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void walkerStruckOnTheWayStrikesBack(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 21);
        Mob guest = walker(player, EntityTypes.VINDICATOR, FIGHT);
        context.runAfterDelay(REACT_TICKS, () -> {
            strike(player, guest);
            check(context, guest.getTarget() == player, "路上挨打没盯上打他的人：" + guest.getTarget());
            context.runAfterDelay(REACT_TICKS, () -> {
                check(context, guest.getTarget() == player && !guest.isNoAi(), "还着手又丢了对手：" + guest.getTarget());
                finish(context, fixture, guest);
            });
        });
    }

    private static Mob walker(ServerPlayer player, EntityType<? extends Mob> type, String profile) {
        Mob guest = HumanoidVisitors.approach(player, UUID.randomUUID(), Component.literal("来客"),
                new HumanoidVisitors.Guest<>(type, null), HumanoidApproaches.Plan.DEFAULT).orElseThrow();
        HumanoidReactions.assign(guest, profile, "walker", null);
        return guest;
    }

    @GameTest(maxTicks = TIMEOUT)
    public void helplessOnlyBegs(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 3);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), PLEAD, "a", null);
        Vec3 at = guest.position();
        strike(player, guest);
        context.runAfterDelay(REACT_TICKS / 2, () -> {
            strike(player, guest);
            context.runAfterDelay(REACT_TICKS, () -> {
                check(context, HumanoidReactions.busy(guest) && guest.position().distanceTo(at) < 1,
                        "跑不了的人挨打以后挪了地方或没反应：" + guest.position());
                check(context, said(guest, ".plead."), "没求饶");
                finish(context, fixture, guest);
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void guardPleaderShieldsThenRuns(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 4);
        Mob guest = guest(context, player, EntityTypes.WANDERING_TRADER, ahead(player, 3), GUARD_PLEAD, "a", null);
        strike(player, guest);
        context.runAfterDelay(REACT_TICKS / 2, () -> {
            check(context, guest.isNoAi() && phases(guest).contains(HumanoidReactions.Phase.PLEADING),
                    "护着东西求饶时没停下");
            strike(player, guest);
            context.runAfterDelay(REACT_TICKS, () -> {
                check(context, phases(guest).contains(HumanoidReactions.Phase.FLEEING), "再挨打没抱着东西跑");
                finish(context, fixture, guest);
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void allyComesToHelpAndPanicSpreads(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 5);
        Mob victim = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), FLEE, "camp", null);
        Mob friend = guest(context, player, EntityTypes.VINDICATOR, ahead(player, 6), FIGHT, "camp", null);
        Mob bystander = guest(context, player, EntityTypes.VILLAGER, ahead(player, 5), FLEE, "camp", null);
        Mob stranger = guest(context, player, EntityTypes.VINDICATOR, ahead(player, 7), FIGHT, "other", null);
        strike(player, victim);
        context.runAfterDelay(REACT_TICKS / 2, () -> {
            check(context, friend.getTarget() == player, "同伙挨打，会武的同伴没来帮：" + friend.getTarget());
            check(context, HumanoidReactions.busy(bystander) && !bystander.isNoAi(), "同伙挨打，不会武的同伴没跟着跑");
            check(context, stranger.getTarget() == null && !HumanoidReactions.busy(stranger), "不相干的人也来了");
            finish(context, fixture, victim, friend, bystander, stranger);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void keeperHidesThenWalksBackToPost(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 6);
        BlockPos post = ahead(player, 3);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, post, KEEPER, "shop", post);
        strike(player, guest);
        // 到时限前报出走到了哪一步、人在哪，免得只剩一句「超时」。
        context.runAfterDelay(TIMEOUT - 20, () -> context.fail("躲开后没回岗：经过 " + phases(guest) + "，人在 "
                + guest.position() + "，岗位 " + post.toShortString() + "，状态 "
                + (HumanoidReactions.busy(guest) ? "反应中" : "已交还")));
        waitUntil(context, () -> phases(guest).contains(HumanoidReactions.Phase.HIDDEN), () -> {
            check(context, guest.isAlive() && !guest.isRemoved(), "有岗位的人躲开就没了");
            waitUntil(context, () -> phases(guest).contains(HumanoidReactions.Phase.RETURNED), () -> {
                check(context, guest.position().distanceTo(Vec3.atBottomCenterOf(post)) < 1.5,
                        "没走回岗位：" + guest.position() + " 岗位 " + post.toShortString());
                check(context, !HumanoidReactions.busy(guest) && guest.isNoAi(), "回到岗位没交还剧情");
                finish(context, fixture, guest);
            });
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void sentHomeInSightWalksBackInsteadOfJumping(GameTestHelper context) {
        // 剧情收场叫人回岗（清江渡的船娘）：玩家看着他、也看着岗位，他一步步走回去，不瞬移；到了交还剧情。
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 11);
        BlockPos post = ahead(player, 3);
        BlockPos away = ahead(player, 12);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, away, KEEPER, "ferry", null);
        double[] nearest = {guest.position().distanceTo(Vec3.atBottomCenterOf(post))};
        check(context, HumanoidReactions.walkHome(guest, post), "挂了配置的人叫不回岗");
        check(context, HumanoidReactions.busy(guest), "叫回岗以后不算在反应里，剧情会去摆他");
        context.runAfterDelay(TIMEOUT - 20, () -> context.fail("叫回岗没走到：经过 " + phases(guest) + "，人在 "
                + guest.position() + "，岗位 " + post.toShortString()));
        waitUntil(context, () -> {
            // 每刻量一次：一刻里挪近好几格就是瞬移，不是走。
            double now = guest.position().distanceTo(Vec3.atBottomCenterOf(post));
            check(context, nearest[0] - now < 2, "一刻里挪近了 " + (nearest[0] - now) + " 格，当面瞬移了");
            nearest[0] = Math.min(nearest[0], now);
            return phases(guest).contains(HumanoidReactions.Phase.RETURNED);
        }, () -> {
            check(context, guest.position().distanceTo(Vec3.atBottomCenterOf(post)) < 1.5,
                    "没走回岗位：" + guest.position() + " 岗位 " + post.toShortString());
            check(context, !HumanoidReactions.busy(guest) && guest.isNoAi(), "回到岗位没交还剧情");
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void sentHomeUnseenGoesBackAtOnce(GameTestHelper context) {
        // 人和岗位都在玩家身后（谁也看不见）：不必走，当场回到岗位交还。
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 12);
        BlockPos post = ahead(player, -4);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, -14), KEEPER, "ferry", null);
        check(context, !HumanoidVisitors.seen(context.getLevel(), post), "前提不成立：玩家看得见身后的岗位");
        check(context, HumanoidReactions.walkHome(guest, post), "挂了配置的人叫不回岗");
        context.runAfterDelay(REACT_TICKS, () -> {
            check(context, guest.position().distanceTo(Vec3.atBottomCenterOf(post)) < 1.5,
                    "没人看见也没回到岗位：" + guest.position() + " 岗位 " + post.toShortString());
            check(context, !HumanoidReactions.busy(guest), "回到岗位没交还剧情");
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void blockedBlowStillProvokes(GameTestHelper context) {
        // 剧情拦下了伤害（人打不伤）也照样反应。
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 7);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), FLEE, "a", null);
        float health = guest.getHealth();
        HumanoidReactions.provoke(guest, player);
        context.runAfterDelay(REACT_TICKS, () -> {
            check(context, guest.getHealth() == health && HumanoidReactions.busy(guest) && !guest.isNoAi(),
                    "没掉血的一下没引起反应");
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void spotGuestComesFromOutOfSightAndStopsOnSpot(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 8);
        BlockPos spot = ahead(player, 4);
        check(context, HumanoidVisitors.seen(context.getLevel(), spot), "前提不成立：玩家看不见面前的站位");
        UUID visit = UUID.randomUUID();
        Mob guest = HumanoidVisitors.enter(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null), spot).orElseThrow();
        check(context, !HumanoidVisitors.ready(guest), "站位有人看着却当场出现");
        check(context, guest.position().distanceTo(Vec3.atBottomCenterOf(spot))
                >= HumanoidVisitors.TO_SPOT.nearest() - 1, "生成点离站位太近：" + guest.position());
        check(context, !HumanoidVisitors.seen(context.getLevel(), guest.blockPosition()),
                "生成在玩家看得见的地方：" + guest.position());
        waitUntil(context, () -> HumanoidVisitors.ready(guest), () -> {
            check(context, guest.position().distanceTo(Vec3.atBottomCenterOf(spot)) < 0.5,
                    "没站到站位上：" + guest.position() + " 站位 " + spot.toShortString());
            check(context, guest.isNoAi(), "到了站位没交给发起方");
            HumanoidApproaches.release(visit);
            finish(context, fixture, guest);
        });
    }

    /** 没有村民大脑的也要走到站位那一格，不许停在相邻一格、拖到超时。 */
    @GameTest(maxTicks = TIMEOUT)
    public void brainlessSpotGuestReachesTheVerySpot(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, SPOT_LANE);
        BlockPos spot = ahead(player, 4);
        UUID visit = UUID.randomUUID();
        Mob guest = HumanoidVisitors.enter(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VINDICATOR, null), spot).orElseThrow();
        check(context, !HumanoidVisitors.ready(guest), "站位有人看着却当场出现");
        waitUntil(context, () -> HumanoidApproaches.phase(visit)
                .filter(phase -> phase != HumanoidApproaches.Phase.WALKING).isPresent(), () -> {
            check(context, HumanoidApproaches.phase(visit).orElseThrow() == HumanoidApproaches.Phase.ARRIVED,
                    "没走到站位就放弃了：" + guest.position() + " 站位 " + spot.toShortString());
            check(context, guest.blockPosition().equals(spot), "没站到站位上：" + guest.position());
            HumanoidApproaches.release(visit);
            finish(context, fixture, guest);
        });
    }

    /** 没走到、已经在走开的人不算到了：发起方不能对着他的背影开口。 */
    @GameTest(maxTicks = TIMEOUT)
    public void guestWhoGaveUpIsNotReady(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, SPOT_LANE + 1);
        UUID visit = UUID.randomUUID();
        var hurried = new HumanoidApproaches.Plan(24, 48, 0.8, GIVE_UP_TICKS);
        Mob guest = HumanoidVisitors.approachSpot(player, visit, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null), ahead(player, 4), hurried).orElseThrow();
        waitUntil(context, () -> HumanoidApproaches.phase(visit)
                .filter(HumanoidApproaches.Phase.FAILED::equals).isPresent(), () -> {
            check(context, HumanoidVisitors.withdrawing(guest), "没走到却没在走开");
            check(context, !HumanoidVisitors.ready(guest), "没走到、正在走开的人算成了到了站位");
            HumanoidApproaches.release(visit);
            finish(context, fixture, guest);
        });
    }

    @GameTest(maxTicks = TIMEOUT)
    public void unseenSpotGuestIsAlreadyThere(GameTestHelper context) {
        // 站位在玩家身后：本来就在，当场站好。
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 9);
        BlockPos spot = ahead(player, -4);
        check(context, !HumanoidVisitors.seen(context.getLevel(), spot), "前提不成立：玩家看得见身后的站位");
        Mob guest = HumanoidVisitors.enter(player, UUID.randomUUID(), Component.literal("来客"),
                new HumanoidVisitors.Guest<>(EntityTypes.VILLAGER, null), spot).orElseThrow();
        check(context, HumanoidVisitors.ready(guest)
                && guest.position().distanceTo(Vec3.atBottomCenterOf(spot)) < 0.5, "没人看着的站位却没当场站好");
        finish(context, fixture, guest);
    }

    @GameTest(maxTicks = TIMEOUT)
    public void watchedGuestWalksAwayInsteadOfVanishing(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 10);
        UUID visit = UUID.randomUUID();
        Mob guest = HumanoidVisitors.arrive(context.getLevel(), ahead(player, 4), visit, Component.literal("来客"))
                .orElseThrow();
        HumanoidVisitors.depart(context.getLevel(), visit);
        check(context, !guest.isRemoved() && HumanoidVisitors.withdrawing(guest), "玩家看着时当面消失了");
        context.runAfterDelay(REACT_TICKS, () -> {
            check(context, guest.isRemoved() || guest.distanceTo(player) > 6, "送走的人没走远");
            finish(context, fixture, guest);
        });
    }

    /** 走开途中再挨打：先走一段、挨打后等它换步子、再量一段。 */
    private static final int STROLL_TICKS = 40;
    private static final int PICK_UP_TICKS = 20;
    /** 量的这 40 刻里，按步走开最多八格出头，逃命要十六格往上。 */
    private static final double RAN = 11;

    @GameTest(maxTicks = TIMEOUT)
    public void struckWhileWalkingAwayBreaksIntoARun(GameTestHelper context) {
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 14);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 3), FLEE, "a", null);
        HumanoidVisitors.withdraw(guest, player.getUUID());
        // 剧情先收场叫他走开、同一下的伤害随后才到：这一下不算「走着又挨了打」。
        strike(player, guest);
        context.runAfterDelay(STROLL_TICKS, () -> {
            check(context, HumanoidVisitors.withdrawing(guest) && !HumanoidVisitors.fleeing(guest),
                    "叫他走开的那一下就把他打跑了，或没在走");
            strike(player, guest);
            check(context, HumanoidVisitors.fleeing(guest), "走着又挨了打，没改成逃");
            check(context, !HumanoidReactions.busy(guest), "走着又挨了打，另起了反应");
            context.runAfterDelay(PICK_UP_TICKS, () -> {
                Vec3 from = guest.position();
                context.runAfterDelay(STROLL_TICKS, () -> {
                    double ran = guest.position().distanceTo(from);
                    check(context, guest.isRemoved() || ran >= RAN, "走着又挨了打还在踱步：" + STROLL_TICKS + " 刻挪了 "
                            + ran + " 格");
                    finish(context, fixture, guest);
                });
            });
        });
    }

    // ---- 场地 ----

    private static Mob guest(GameTestHelper context, ServerPlayer player, EntityType<? extends Mob> type,
                             BlockPos feet, String profile, String side, BlockPos home) {
        return guest(context, UUID.randomUUID(), type, null, feet, profile, side, home);
    }

    private static Mob guest(GameTestHelper context, UUID id, EntityType<? extends Mob> type,
                             dev.kizuna.meridian.humanoid.server.HumanoidTier tier, BlockPos feet, String profile,
                             String side, BlockPos home) {
        Mob mob = HumanoidVisitors.arrive(context.getLevel(), feet, id, Component.literal("来客"),
                new HumanoidVisitors.Guest<>(type, tier)).orElseThrow(() -> new AssertionError("来客站不住：" + feet));
        HumanoidReactions.assign(mob, profile, side, home);
        return mob;
    }

    private static void strike(ServerPlayer player, Mob mob) {
        var level = (ServerLevel) mob.level();
        mob.invulnerableTime = 0;
        mob.hurtServer(level, level.damageSources().playerAttack(player), 1.0F);
    }

    private static BlockPos ahead(ServerPlayer player, int blocks) {
        // 玩家朝南（+z）站：正数在面前，负数在身后。
        BlockPos column = player.blockPosition().offset(0, 0, blocks);
        return player.level().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
    }

    /** 身上还挂着哪几段反应剪辑。 */
    private static List<String> clips(Mob mob) {
        return MobAnimationServer.snapshot(mob).stream().map(request -> request.getPlay().getAnimationId())
                .filter(id -> id.startsWith("gesture_react_")).toList();
    }

    private static boolean said(Mob mob, String part) {
        return SAID.getOrDefault(mob.getUUID(), List.of()).stream().anyMatch(key -> key.contains(part));
    }

    private static List<HumanoidReactions.Phase> phases(Mob mob) {
        return PHASES.getOrDefault(mob.getUUID(), List.of());
    }

    private static void stand(GameTestHelper context, ServerPlayer player, int lane) {
        // 送到远离场地的平地上，朝南站；四周区块加强制加载票，跑开、走来的人才走得动。
        BlockPos column = context.absolutePos(BlockPos.ZERO).offset(APART, 0, APART + lane * LANE);
        int chunkX = SectionPos.blockToSectionCoord(column.getX());
        int chunkZ = SectionPos.blockToSectionCoord(column.getZ());
        var forced = new ArrayList<long[]>();
        for (int dx = -CHUNKS; dx <= CHUNKS; dx++) {
            for (int dz = -CHUNKS; dz <= CHUNKS; dz++) {
                context.getLevel().getChunk(chunkX + dx, chunkZ + dz);
                if (context.getLevel().setChunkForced(chunkX + dx, chunkZ + dz, true /* forced */)) {
                    forced.add(new long[] {chunkX + dx, chunkZ + dz});
                }
            }
        }
        FORCED.put(player.getUUID(), forced);
        BlockPos ground = context.getLevel().getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
        run(context, "tp " + player.getScoreboardName() + " " + ground.getX() + " " + ground.getY() + " "
                + ground.getZ() + " 0 0");
        player.level().getChunkSource().move(player);
    }

    private static void finish(GameTestHelper context, CrisisTestPlayer fixture, Mob... mobs) {
        clear(context, fixture, mobs);
        context.succeed();
    }

    private static void clear(GameTestHelper context, CrisisTestPlayer fixture, Mob... mobs) {
        for (Mob mob : mobs) {
            HumanoidReactions.forget(mob);
            mob.discard();
        }
        for (long[] chunk : FORCED.getOrDefault(fixture.player().getUUID(), List.of())) {
            context.getLevel().setChunkForced((int) chunk[0], (int) chunk[1], false /* forced */);
        }
        FORCED.remove(fixture.player().getUUID());
        fixture.close();
    }

    /** 下了逃跑令时人还悬着：先悬这么多刻（walk 每 20 刻重起一次，至少落空一轮），落地后这么多刻内要离开原位。 */
    private static final int HANG_TICKS = 30;
    private static final int LANDED_WALK_TICKS = 60;
    private static final double LEFT_SPOT = 2;

    @GameTest(maxTicks = TIMEOUT)
    public void airborneFleerSetsOffOnceLanded(GameTestHelper context) {
        // orch 12-18 05:10：鬼市里的人被叫撤时没着地、寻路起不来；要证明这一轮起不来，落地后下一轮照起，不是放弃。
        // 用无重力把人吊在半空，模拟「区块还没算实体、不落」的那段：吊着时 walk 起不了路，放下来后要自己走开。
        var fixture = CrisisTestPlayer.create(context);
        var player = fixture.player();
        stand(context, player, 13);
        Mob guest = guest(context, player, EntityTypes.VILLAGER, ahead(player, 4), FLEE, "a", null);
        guest.setNoGravity(true);
        guest.setPos(guest.getX(), guest.getY() + 3, guest.getZ());
        guest.setDeltaMovement(Vec3.ZERO);
        HumanoidVisitors.flee(guest, player.getUUID());
        context.runAfterDelay(HANG_TICKS, () -> {
            check(context, !guest.onGround() && HumanoidVisitors.withdrawing(guest), "吊着的人落了地或没在撤");
            guest.setNoGravity(false);
            landed(context, fixture, guest, guest.position(), -1, 0);
        });
    }

    private static void landed(GameTestHelper context, CrisisTestPlayer fixture, Mob guest, Vec3 hung, int landedAt,
                               int tick) {
        int at = landedAt < 0 && guest.onGround() ? tick : landedAt;
        double moved = Math.hypot(guest.getX() - hung.x, guest.getZ() - hung.z);
        if (at >= 0 && moved >= LEFT_SPOT) {
            finish(context, fixture, guest);
            return;
        }
        check(context, !guest.isRemoved(), "落地前后人没了");
        check(context, at < 0 ? tick < LANDED_WALK_TICKS : tick - at < LANDED_WALK_TICKS,
                at < 0 ? "放下来 " + tick + " 刻还没着地" : "落地 " + (tick - at) + " 刻还没走开，只挪了 " + moved);
        context.runAfterDelay(1, () -> landed(context, fixture, guest, hung, at, tick + 1));
    }
}
