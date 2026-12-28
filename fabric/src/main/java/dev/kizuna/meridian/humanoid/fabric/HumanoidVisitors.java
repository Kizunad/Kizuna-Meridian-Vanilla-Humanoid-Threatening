package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.humanoid.server.HumanoidSpecies;
import dev.kizuna.meridian.humanoid.server.HumanoidTier;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.phys.Vec3;

/** 单人在约定地点赴会，场次归属及结束条件由发起方保存。 */
public final class HumanoidVisitors {
    static final String VISITOR = "meridian_humanoid.visitor";
    private static final String OPPONENT = "meridian_humanoid.opponent.";
    public static final String YOUTH = "meridian_humanoid.young";

    public record Guest<T extends Mob>(EntityType<T> type, HumanoidTier tier) { }

    // 手上直接拿着来客：区块方块已加载、实体分区还不可访问时，按 uuid 查不到它，引用照样能用。只在服务端主线程读写。
    private static final Map<UUID, Mob> GUESTS = new HashMap<>();

    private HumanoidVisitors() { }

    static void register() {
        // arrive 创建的来客和旧存档重新载入的来客，都以持久的访客标签认领。
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob mob && entity.entityTags().contains(VISITOR)) {
                entity.addTag("meridian.no_taunt");
                GUESTS.put(mob.getUUID(), mob);
            }
        });
        // 分区转为不可访问时也会走卸载回调，那时实体还在，不能放掉引用；只放掉真正移除了的。
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (entity.isRemoved()) {
                GUESTS.remove(entity.getUUID(), entity);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> GUESTS.clear());
        HumanoidApproaches.register();
        HumanoidTravels.register();
        HumanoidReactions.register();
        HumanoidSwim.register();
    }

    public static Optional<Villager> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name) {
        return arrive(level, feet, visit, name, EntityTypes.VILLAGER);
    }

    /** 生成任一类人物种的来客，入世后照常认领身体；何时恢复行动由发起方决定。 */
    public static <T extends Mob> Optional<T> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name,
                                                     EntityType<T> type) {
        return arrive(level, feet, visit, name, new Guest<>(type, null));
    }

    /** 有指定出生档的访客在认领身体、生成随身背囊前就带上其档位。 */
    public static <T extends Mob> Optional<T> arrive(ServerLevel level, BlockPos feet, UUID visit, Component name,
                                                     Guest<T> form) {
        var type = form.type();
        // 同一次赴约可以在重登后重新绑定已经在场的来客。
        var present = present(level, visit);
        if (present.isPresent() && type.tryCast(present.get()) != null) {
            return Optional.of(type.tryCast(present.get()));
        }
        // 矮草、花这类可穿行的方块不挡落脚。
        if (!level.hasChunkAt(feet) || !level.getBlockState(feet.below()).isSolid()
                || !passable(level, feet) || !passable(level, feet.above())) {
            return Optional.empty();
        }
        var guest = type.create(level, EntitySpawnReason.EVENT);
        if (guest == null) {
            return Optional.empty();
        }
        guest.setUUID(visit);
        guest.setPos(Vec3.atBottomCenterOf(feet));
        if (!level.noCollision(guest)) {
            return Optional.empty();
        }
        guest.setCustomName(name);
        if (form.tier() != null) {
            guest.addTag(HumanoidTier.TAG_PREFIX + form.tier().id());
        }
        guest.setPersistenceRequired();
        guest.setNoAi(true /* noAi */);
        guest.addTag(VISITOR);
        if (level.addFreshEntity(guest)) {
            // 同一次赴约的上一位撤走时卸载了、撤退那边还没放掉：新来的这位不是在撤的人（清江渡船娘）。
            CrisisRaiders.dismiss(visit);
            GUESTS.put(visit, guest);
            return Optional.of(guest);
        }
        return Optional.empty();
    }

    /** 这次赴约在这个世界里还在场的来客：先认手上的引用，引用已移除或不在这个世界再按 uuid 找。 */
    private static Optional<Mob> present(ServerLevel level, UUID visit) {
        Mob held = GUESTS.get(visit);
        if (held != null && !held.isRemoved() && held.level() == level && held.entityTags().contains(VISITOR)) {
            return Optional.of(held);
        }
        if (level.getEntity(visit) instanceof Mob found && found.entityTags().contains(VISITOR)) {
            GUESTS.put(visit, found);
            return Optional.of(found);
        }
        return Optional.empty();
    }

    /**
     * 从远处走来：在所有玩家都看不见的地方、离这名玩家 32–64 格处生成，自己走到他身边 5 格内停下、转向他、关掉 AI。
     * 走不到就转成撤走。找不到看不见又走得到的落脚点、或全服在路上的来客已满时为空，发起方过一会儿再试。
     * 走到哪一步看 {@link HumanoidApproaches#phase}；接管后调 {@link HumanoidApproaches#release}。
     */
    public static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                       Guest<T> form) {
        return approach(player, visit, name, form, HumanoidApproaches.Plan.DEFAULT);
    }

    /** 同上，距离和时限由发起方定。 */
    public static <T extends Mob> Optional<T> approach(ServerPlayer player, UUID visit, Component name,
                                                       Guest<T> form, HumanoidApproaches.Plan plan) {
        return HumanoidApproaches.approach(player, visit, name, form, plan);
    }

    /** 剧情里有指定站位（摊位、座位、擂台位）时用：落脚点离那一位 24–48 格外、谁也看不见，走到那一格正中停下。 */
    public static final HumanoidApproaches.Plan TO_SPOT = new HumanoidApproaches.Plan(24, 48, 0.8, 1200);

    /**
     * 从远处走到指定站位：在所有玩家都看不见的地方生成，自己走到 {@code spot} 停下、转向这名玩家、关掉 AI。
     * 室内的站位从门外走进来。走不到转成撤走；找不到落脚点或在路上的来客已满时为空，发起方过一会儿再试。
     * 同一次来访已经在路上就交回在路上的那一个；已经到了、在场的，照 {@link #arrive} 认回同一个人。
     */
    public static <T extends Mob> Optional<T> approachSpot(ServerPlayer player, UUID visit, Component name,
                                                           Guest<T> form, BlockPos spot) {
        return approachSpot(player, visit, name, form, spot, TO_SPOT);
    }

    /** 同上，距离和时限由发起方定。 */
    public static <T extends Mob> Optional<T> approachSpot(ServerPlayer player, UUID visit, Component name,
                                                           Guest<T> form, BlockPos spot,
                                                           HumanoidApproaches.Plan plan) {
        var present = present(player.level(), visit);
        if (present.isPresent() && !HumanoidApproaches.onTheWay(present.get())
                && form.type().tryCast(present.get()) != null) {
            return Optional.of(form.type().tryCast(present.get()));
        }
        return HumanoidApproaches.approachSpot(player, visit, name, form, spot, plan);
    }

    private static boolean passable(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        return state.getCollisionShape(level, pos).isEmpty() && state.getFluidState().isEmpty();
    }

    /**
     * 送走这次赴约的来客。有玩家看得见他时不当面消失（用户 12-15）：背离最近的玩家走远、没人看见才消失；
     * 没人看得见就当场清走。之后同一次赴约再请，来的是新的一位。
     */
    public static void depart(ServerLevel level, UUID visit) {
        // 用手上的引用清：实体分区还不可访问时按 uuid 查不到，清不掉就成了孤儿。
        // 不可访问分区里的实体移除时不再走卸载回调，这里自己放掉引用。
        present(level, visit).ifPresent(guest -> {
            GUESTS.remove(visit, guest);
            HumanoidReactions.forget(guest);
            HumanoidApproaches.release(visit);
            if (guest.isAlive() && level.isPositionEntityTicking(guest.blockPosition())
                    && !HumanoidApproaches.unwatched(level, guest.position(), SEEN_WITHIN)) {
                var nearest = level.getNearestPlayer(guest, -1);
                leave(guest, nearest == null ? guest.getUUID() : nearest.getUUID(), false /* fleeing */);
                // 走着的人不再算这次赴约的来客：同一次赴约再请时不认回他。
                guest.removeTag(VISITOR);
                return;
            }
            guest.discard();
        });
    }

    /** 当面消失、当面出现按多远内的玩家算。 */
    private static final double SEEN_WITHIN = 48;

    /** 这一格此刻有没有哪名玩家看得见（站在那儿的人的头和脚）。 */
    public static boolean seen(ServerLevel level, BlockPos feet) {
        return !HumanoidApproaches.unwatched(level, Vec3.atBottomCenterOf(feet), SEEN_WITHIN);
    }

    /**
     * 请来客到指定站位，不在玩家眼前凭空出现：站位此刻没人看得见（屋里、背后、隔着墙）就当场站在那儿，
     * 算「本来就在」；有人看得见就从远处走来（{@link #approachSpot}）。已在场、已在路上的认回同一个人。
     * 还在路上时 {@link #ready} 为假，发起方等他到了再开口、再摆姿势。找不到落脚点时为空，过一会儿再试。
     */
    public static <T extends Mob> Optional<T> enter(ServerPlayer player, UUID visit, Component name, Guest<T> form,
                                                    BlockPos spot) {
        var present = present(player.level(), visit);
        if (present.isPresent()) {
            return Optional.ofNullable(form.type().tryCast(present.get()));
        }
        if (!seen(player.level(), spot)) {
            WAITING.remove(visit);
            return arrive(player.level(), spot, visit, name, form);
        }
        var walking = approachSpot(player, visit, name, form, spot);
        long now = player.level().getServer().getTickCount();
        WAITING.values().removeIf(since -> now - since > ENTER_HOLD * 20);
        if (walking.isPresent()) {
            WAITING.remove(visit);
            return walking;
        }
        // 一直找不到看不见的地方走来（四下敞亮、近处区块没载）：过了 ENTER_HOLD 放宽找的范围（近处屋后、更远处）；
        // 仍找不到就接着等——站位一没人看着（背过身、隔了墙、走开了）上面那条就当场放好。绝不当面站上去，
        // 全程被盯着就一直不出现（orch 12-16 20:14，用户规矩：NPC 不许刷在玩家面前）。
        if (now - WAITING.computeIfAbsent(visit, ignored -> now) < ENTER_HOLD) {
            return Optional.empty();
        }
        var wider = approachSpot(player, visit, name, form, spot, WIDER);
        if (wider.isPresent()) {
            WAITING.remove(visit);
        }
        return wider;
    }

    /** 久找不到时放宽：近到 8 格（屋后、墙角背面）、远到 64 格，照样要谁也看不见。 */
    public static final HumanoidApproaches.Plan WIDER = new HumanoidApproaches.Plan(8, 64, 0.8, 1200);

    /**
     * 「本来就在」的人（屋里、岗位上、榻上）此刻能不能现身：那一处没人看得见就能；有人看着就等，
     * 等到没人看着那一刻（背过身、隔了墙、走开了）再放——一直被盯着就一直不出现，绝不当面冒出来
     * （orch 12-16 20:14 改定，取代先前「推迟几秒后照样现身」）。key 留着给发起方区分各自的一次来访。
     */
    public static boolean clearToAppear(ServerLevel level, BlockPos feet, Object key) {
        return !seen(level, feet);
    }

    /** 这次来访（或 {@link #clearToAppear} 的 key）从头一回被挡起，过了几刻（服务器刻）。 */
    private static final Map<Object, Long> WAITING = new HashMap<>();
    /** 找不到地方走来时照常找这么久（刻），之后放宽范围再找（{@link #WIDER}）。 */
    public static final long ENTER_HOLD = 600;

    /** 同上，村民身子。 */
    public static Optional<Villager> enter(ServerPlayer player, UUID visit, Component name, BlockPos spot) {
        return enter(player, visit, name, new Guest<>(EntityTypes.VILLAGER, null), spot);
    }

    /** 来客到了站位、交给发起方了：不在走来的路上，也不是没走到或已告辞、正在走开（{@link #withdrawing}）。 */
    public static boolean ready(Mob guest) {
        return guest.isAlive() && !HumanoidApproaches.onTheWay(guest) && !withdrawing(guest);
    }

    public static Mob swordsman(ServerLevel level, BlockPos feet, Component name) {
        var selection = new HumanoidSpawns.Selection(HumanoidSpecies.VINDICATOR, HumanoidTier.TRUE_QI);
        var guest = HumanoidSpawns.spawn(level, selection, Vec3.atBottomCenterOf(feet), EntitySpawnReason.EVENT);
        guest.setCustomName(name);
        guest.setPersistenceRequired();
        guest.setNoAi(true /* noAi */);
        return guest;
    }

    /** 来客追打指定居民，接触且能看到对方时才走原版伤害入口。 */
    public static void pursue(ServerLevel level, Mob guest, Villager resident) {
        if (!guest.entityTags().contains(VISITOR) || !guest.isAlive() || !resident.isAlive()) {
            return;
        }
        guest.setPose(Pose.STANDING);
        guest.setNoAi(false /* noAi */);
        guest.getNavigation().moveTo(resident, HumanoidRunning.pace(guest));
        if (guest.isWithinMeleeAttackRange(resident) && guest.hasLineOfSight(resident)) {
            guest.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            resident.hurtServer(level, level.damageSources().mobAttack(guest), VISITOR_STRIKE);
        }
    }

    private static final float VISITOR_STRIKE = 2.0F;
    private static final double VILLAGER_PACE = 0.65;
    /** 上面那个倍率对应的移动属性基值（村民的）；流浪商人的是 0.7，不折算同一倍率要快一倍。 */
    private static final double VILLAGER_SPEED = 0.5;
    /** 撤走的人没人看得见时，要离所有玩家这么远、又从开始撤的地方走出 {@link #GONE_WALK} 格，才算走了、消失。 */
    public static final double GONE_GAP = CrisisRetreats.GONE_GAP;
    /** 见 {@link #GONE_GAP}。 */
    public static final double GONE_WALK = CrisisRetreats.GONE_WALK;
    /** 停下时离地的最多往下找这么多格地面。 */
    private static final double LANDING = 3;

    /** 双方由同一现场选出，沿可走路径接近；只有到身边且看得见时才打中。 */
    public static void engage(Mob guest, net.minecraft.world.entity.LivingEntity opponent) {
        if (!guest.entityTags().contains(VISITOR) || !guest.isAlive() || !opponent.isAlive()
                || guest.level() != opponent.level()) {
            return;
        }
        guest.setNoAi(false /* noAi */);
        String allowed = OPPONENT + opponent.getStringUUID();
        if (!guest.entityTags().contains(allowed)) {
            clearOpponent(guest);
            guest.addTag(allowed);
        }
        guest.setTarget(opponent);
        if (!HumanoidReach.holding(guest)) {
            guest.getNavigation().moveTo(opponent, HumanoidRunning.pace(guest));
        }
        if (guest.isWithinMeleeAttackRange(opponent) && guest.hasLineOfSight(opponent)) {
            guest.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
            var level = (ServerLevel) guest.level();
            opponent.hurtServer(level, level.damageSources().mobAttack(guest), VISITOR_STRIKE);
        }
    }

    static boolean acceptsOpponent(Mob guest, net.minecraft.world.entity.LivingEntity target) {
        if (target == null || !guest.entityTags().contains(VISITOR)) {
            return true;
        }
        if (HumanoidApproaches.onTheWay(guest) || HumanoidTravels.travelling(guest)) {
            // 走来路上的来客、沿路走过的过路人只接受清空目标。
            return false;
        }
        for (String tag : guest.entityTags()) {
            if (tag.startsWith(OPPONENT)) {
                return tag.equals(OPPONENT + target.getStringUUID());
            }
        }
        return true;
    }

    private static void clearOpponent(Mob guest) {
        guest.entityTags().stream().filter(tag -> tag.startsWith(OPPONENT)).findFirst().ifPresent(guest::removeTag);
    }

    /** 制服时停下追逐，来客仍能受击、保命或死亡。 */
    public static void restrain(Mob guest) {
        if (guest.entityTags().contains(VISITOR)) {
            clearOpponent(guest);
            guest.setTarget(null);
            halt(guest);
            guest.setPose(Pose.SITTING);
        }
    }

    /**
     * 当场站住、关掉 AI。关了 AI 的生物不再走物理步，走路时的速度会一直留在身上：
     * 看速度判断走没走的（例如 PA-Mobs 的平和待机和手势）就一直当他在走，什么都不摆。所以连速度一起清掉。
     * 重力也跟着停：被打得离了地、正下台阶的，先落到脚下的地面上再停，免得悬在半空。
     */
    public static void halt(Mob guest) {
        guest.getNavigation().stop();
        guest.setAggressive(false);
        if (!guest.onGround() && !guest.isInWater() && !guest.isPassenger()) {
            guest.move(MoverType.SELF, new Vec3(0, -LANDING, 0));
        }
        guest.setDeltaMovement(Vec3.ZERO);
        guest.setNoAi(true /* noAi */);
    }

    /**
     * 走来、走远用的导航速度倍率，按常人步行定。原版地面移动的实际速度随倍率的平方涨：村民倍率 1 是
     * 每秒九格多的飞奔（原版自己走路也只用 0.5），0.65 约每秒四格；流浪商人折算到同样快；灾厄村民这类倍率 1
     * 约每秒五格，照旧。
     */
    static double pace(Mob guest) {
        return guest instanceof AbstractVillager ? VILLAGER_PACE * villagerShare(guest) : 1.0;
    }

    /**
     * 逃命用的导航速度倍率：按他自己的腿算（常人约每秒 5.8 格，练过的更快，伤了、跑累了的更慢），不分村民、商人还是练家子。
     * 自己带着人跑的剧情每秒至少来取一次：越跑越慢，倍率跟着变；取的这段时间里真在跑的，腿上的体力按秒扣。
     */
    public static double fleePace(Mob guest) {
        return HumanoidRunning.flee(guest);
    }

    /** 把按村民定的倍率折算给这个人；只折基值，腿伤、疲惫压在属性上的照样让他慢下来。不是村民类的回 1。 */
    static double villagerShare(Mob guest) {
        return guest instanceof AbstractVillager
                ? VILLAGER_SPEED / guest.getAttributeBaseValue(Attributes.MOVEMENT_SPEED) : 1.0;
    }

    /** 访客沿撤退路径自行走远，保留随身实物直到实际退场。 */
    public static void withdraw(Mob guest, UUID owner) {
        leave(guest, owner, false /* fleeing */);
    }

    /** 同 {@link #withdraw}，但是逃命：剧情里被打跑、夺门而逃的用这个，村民类不按步行走。 */
    public static void flee(Mob guest, UUID owner) {
        leave(guest, owner, true /* fleeing */);
    }

    private static void leave(Mob guest, UUID owner, boolean fleeing) {
        if (guest.entityTags().contains(VISITOR)) {
            clearOpponent(guest);
            guest.addTag(CrisisArrivals.RAIDER_TAG);
            guest.setTarget(null);
            guest.setNoAi(false /* noAi */);
            CrisisRaiders.withdraw(guest, owner, fleeing);
        }
    }

    /** 这位访客是不是已经在撤（{@link #withdraw} 以后、走远消失以前）。 */
    public static boolean withdrawing(Mob guest) {
        return CrisisRaiders.retreating(guest);
    }

    /** 在撤，而且是逃命（{@link #flee}，或走开途中又挨了打），不是按步行走开。 */
    public static boolean fleeing(Mob guest) {
        return CrisisRaiders.fleeing(guest);
    }
}
