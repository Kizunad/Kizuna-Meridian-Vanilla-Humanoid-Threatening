package dev.kizuna.meridian.origin.fabric;

import dev.kizuna.meridian.origin.server.OriginRecords;
import net.minecraft.server.level.ServerPlayer;

/** 用旧版已经选定的出身记录构造重登存档。 */
public final class OldOriginFixture {
    private static final String LEGACY_FIRST_GRANT = "#0";

    private OldOriginFixture() { }

    public static void save(ServerPlayer player, String id) {
        var bodies = new OriginBodies();
        var body = bodies.read(player).orElseThrow();
        var chosen = OriginRecords.assigned(OriginRecords.read(body), id, 1);
        // 旧版按「出身#talents 下标」记账；照旧版写法直接拼，读回时由 Origin 迁移，不借新版的记账接口。
        var granted = OriginRecords.granted(chosen, id + LEGACY_FIRST_GRANT);
        bodies.write(player, body, granted);
    }
}
