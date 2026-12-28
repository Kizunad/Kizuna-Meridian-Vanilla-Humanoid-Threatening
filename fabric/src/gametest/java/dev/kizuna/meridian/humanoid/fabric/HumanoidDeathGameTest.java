package dev.kizuna.meridian.humanoid.fabric;

import dev.kizuna.meridian.vanilla.fabric.VanillaDamageFabric;
import dev.kizuna.meridian.vanilla.fabric.VanillaDamageTypeTags;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;

/** 绑了身体的类人被指令清除、掉进虚空：真的死，死讯只发一次，东西只掉一份。 */
public final class HumanoidDeathGameTest {
    private static final int VOID_TICKS = 60;
    /** 原版每半秒一下；三秒里最多挨六下。 */
    private static final int VOID_HITS = 6;
    /** 满血至少撑到第四下，和原版一样来得及自救。 */
    private static final int VOID_HITS_LEAST = 4;
    /** 落点是随机的，多摔几个人，免得碰巧没砸中要害就算过。 */
    private static final int VOID_PLAYERS = 20;
    private static final float VOID_DAMAGE = 4;
    /** 死透以后再看这么久，倒地动画放完、实体移除都在里面。 */
    private static final int AFTERMATH = 40;
    private static final List<EntityType<? extends Mob>> PEOPLE = List.of(EntityTypes.VILLAGER,
            EntityTypes.PILLAGER, EntityTypes.WITCH);
    private static final Map<UUID, Tally> WATCHED = new HashMap<>();

    /** 一个人的死讯和掉落各数到几次；信物按名字认，不会数到旁边场地的。 */
    private record Tally(String token, AtomicInteger deaths, AtomicInteger drops) { }

    static {
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            Tally tally = WATCHED.get(entity.getUUID());
            if (tally != null) {
                tally.deaths().incrementAndGet();
            }
        });
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof ItemEntity item && item.getItem().has(DataComponents.CUSTOM_NAME)) {
                String name = item.getItem().get(DataComponents.CUSTOM_NAME).getString();
                WATCHED.values().stream().filter(tally -> tally.token().equals(name))
                        .forEach(tally -> tally.drops().incrementAndGet());
            }
        });
    }

    @GameTest(maxTicks = HumanoidGameTestTicks.DEFAULT_TIMEOUT)
    public void killCommandKillsForGoodAndOnlyOnce(GameTestHelper context) {
        List<Mob> people = PEOPLE.stream().map(type -> person(context, type)).toList();
        for (Mob mob : people) {
            mob.kill(context.getLevel());
            assertDead(context, mob);
            // 尸体还没移除时再来一次，不能又死一回。
            mob.kill(context.getLevel());
        }
        context.runAfterDelay(AFTERMATH, () -> settle(context, people));
    }

    @GameTest(maxTicks = 4 * VOID_TICKS + 2 * AFTERMATH)
    public void theVoidKillsForGoodAndOnlyOnce(GameTestHelper context) {
        List<Mob> people = PEOPLE.stream().map(type -> person(context, type)).toList();
        long start = context.getTick();
        Map<Mob, Long> fell = new HashMap<>();
        // 停在虚空里不动，免得一路掉出去；挨打照原版每 10 刻一下。
        people.forEach(mob -> mob.snapTo(mob.getX(), context.getLevel().getMinY() - 80, mob.getZ()));
        context.onEachTick(() -> people.stream().filter(mob -> !mob.isAlive())
                .forEach(mob -> fell.putIfAbsent(mob, context.getTick() - start)));
        context.startSequence()
                .thenWaitUntil(() -> context.assertTrue(fell.size() == people.size(), "掉进虚空的还活着："
                        + people.stream().filter(mob -> !fell.containsKey(mob))
                        .map(mob -> mob.getType().toShortString() + " 剩 " + mob.getHealth()).toList()))
                .thenExecute(() -> people.forEach(mob -> {
                    System.out.println("[void] " + mob.getType().toShortString() + " 撑了 " + fell.get(mob) + " 刻");
                    context.assertTrue(fell.get(mob) <= VOID_TICKS, mob.getType().toShortString()
                            + " 在虚空里撑了 " + fell.get(mob) + " 刻，该在三秒内死");
                    assertDead(context, mob);
                }))
                .thenExecuteAfter(AFTERMATH, () -> settle(context, people));
    }

    @GameTest
    public void theVoidKillsAPlayerAtTheSamePace(GameTestHelper context) {
        // 落点只许是腿脚：一下的量比胸口的血还多，落在胸口就当场死。
        context.assertTrue(VanillaDamageTypeTags.aim(context.getLevel().damageSources().fellOutOfWorld())
                .filter("legs"::equals).isPresent(), "虚空的伤没有从腿脚吃起");
        for (int i = 0; i < VOID_PLAYERS; i++) {
            fallToDeath(context);
        }
        context.succeed();
    }

    private static void fallToDeath(GameTestHelper context) {
        // 测试玩家不自己走 tick，照原版的点数和次数一下一下打。
        ServerPlayer player = context.makeMockServerPlayerInLevel();
        try {
            player.setGameMode(GameType.SURVIVAL);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            context.assertTrue(VanillaDamageFabric.inspectBody(player).isPresent(), "玩家没绑身体");
            int hits = 0;
            while (player.isAlive() && hits < VOID_HITS) {
                player.invulnerableTime = 0;
                player.hurtServer(context.getLevel(), player.damageSources().fellOutOfWorld(), VOID_DAMAGE);
                hits++;
            }
            System.out.println("[void] player 挨了 " + hits + " 下，剩 " + player.getHealth());
            context.assertTrue(!player.isAlive(), "玩家挨了 " + hits + " 下虚空还活着，剩 " + player.getHealth());
            context.assertTrue(hits >= VOID_HITS_LEAST, "玩家掉进虚空 " + hits + " 下就死了，比原版快");
        } finally {
            context.getLevel().getServer().getPlayerList().remove(player);
        }
    }

    private static Mob person(GameTestHelper context, EntityType<? extends Mob> type) {
        Mob mob = context.spawn(type, 2 + 2 * PEOPLE.indexOf(type), 2, 2);
        mob.setNoAi(true);
        mob.setNoGravity(true);
        context.assertTrue(VanillaDamageFabric.inspectBody(mob).isPresent(), type.toShortString() + " 没绑身体");
        String token = "信物 " + mob.getUUID();
        ItemStack stack = new ItemStack(Items.CARVED_PUMPKIN);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(token));
        mob.setItemSlot(EquipmentSlot.HEAD, stack);
        mob.setGuaranteedDrop(EquipmentSlot.HEAD);
        WATCHED.put(mob.getUUID(), new Tally(token, new AtomicInteger(), new AtomicInteger()));
        return mob;
    }

    private static void assertDead(GameTestHelper context, Mob mob) {
        String who = mob.getType().toShortString();
        context.assertTrue(!mob.isAlive() && mob.getHealth() == 0, who + " 没死，剩 " + mob.getHealth());
        context.assertTrue(((HumanoidEntityAccess) mob).meridian$humanoidBody().snapshot().getVitality().getDead(),
                who + " 倒下了，身体却没记死");
    }

    private static void settle(GameTestHelper context, List<Mob> people) {
        for (Mob mob : people) {
            Tally tally = WATCHED.remove(mob.getUUID());
            String who = mob.getType().toShortString();
            context.assertTrue(mob.isRemoved(), who + " 死了以后还留在世上");
            context.assertTrue(tally.deaths().get() == 1, who + " 的死讯发了 " + tally.deaths() + " 次");
            context.assertTrue(tally.drops().get() == 1, who + " 身上的东西掉了 " + tally.drops() + " 份");
        }
        context.succeed();
    }
}
