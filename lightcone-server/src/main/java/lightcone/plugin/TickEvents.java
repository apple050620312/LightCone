package lightcone.plugin;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.destroystokyo.paper.event.server.ServerTickStartEvent;
import io.papermc.paper.threadedregions.RegionizedServer;
import java.util.Arrays;
import lightcone.config.LightConeConfig;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Entity;
import org.bukkit.event.Event;
import org.bukkit.plugin.RegisteredListener;

/**
 * 每 tick 開始與結束的事件。每個區域各有自己的 tick，標示支援的外掛在每個區域各收到一次；排隊的外掛以為全伺服器
 * 只有一個 tick，常拿它來計時，所以改由全域 tick 觸發，每 tick 開始與結束各一次。
 *
 * <p>觸發時不先停住其他區域：多數外掛只用來計時，每 tick 固定停住兩次的代價太高。處理函式要讀取玩家或世界時，由那些 API
 * 自己取得，規則和其他事件相同。
 */
public final class TickEvents {

    /** 監聽者清單沒有變動時不必重新分類，每個區域每 tick 都會用到。 */
    private record Split(RegisteredListener[] all, RegisteredListener[] queued, RegisteredListener[] direct) {

        private static Split of(final RegisteredListener[] all) {
            return new Split(all,
                Arrays.stream(all).filter(listener -> PluginTiers.isQueued(listener.getPlugin())).toArray(RegisteredListener[]::new),
                Arrays.stream(all).filter(listener -> !PluginTiers.isQueued(listener.getPlugin())).toArray(RegisteredListener[]::new));
        }
    }

    private static final RegisteredListener[] NONE = {};
    private static volatile Split starts = new Split(NONE, NONE, NONE);
    private static volatile Split ends = new Split(NONE, NONE, NONE);

    private TickEvents() {}

    /** 分派事件之前呼叫，選出這次要通知的監聽者。 */
    public static RegisteredListener[] select(final Event event, final RegisteredListener[] listeners) {
        if (listeners.length == 0 || !PluginTiers.hasQueued()) {
            return listeners;
        }
        if (event instanceof ServerTickStartEvent) {
            Split split = starts;
            if (split.all != listeners) {
                starts = split = Split.of(listeners);
            }
            return pick(split);
        }
        if (event instanceof ServerTickEndEvent) {
            Split split = ends;
            if (split.all != listeners) {
                ends = split = Split.of(listeners);
            }
            return pick(split);
        }
        if (event instanceof final EntityAddToWorldEvent added) {
            return withoutTravel(added.getEntity(), listeners);
        }
        if (event instanceof final EntityRemoveFromWorldEvent removed) {
            return withoutTravel(removed.getEntity(), listeners);
        }
        return listeners;
    }

    /** 玩家在同一個世界裡傳送到別的區域時，單一主執行緒的伺服器上沒有離開世界，所以不通知排隊的外掛。 */
    private static RegisteredListener[] withoutTravel(final Entity entity, final RegisteredListener[] listeners) {
        if (!(((CraftEntity)entity).getHandleRaw() instanceof final ServerPlayer player) || !player.lightcone$travelling
            || !LightConeConfig.get().plugins.paperTeleports()) {
            return listeners;
        }
        return Arrays.stream(listeners).filter(listener -> !PluginTiers.isQueued(listener.getPlugin())).toArray(RegisteredListener[]::new);
    }

    private static RegisteredListener[] pick(final Split split) {
        return RegionizedServer.isGlobalTickThread() ? split.queued : split.direct;
    }

    /** 全域 tick 開頭呼叫。 */
    public static void globalStart(final long tick) {
        if (PluginTiers.hasQueued() && ServerTickStartEvent.getHandlerList().getRegisteredListeners().length != 0) {
            new ServerTickStartEvent((int)tick).callEvent();
            RegionAccess.safepoint();
        }
    }

    /**
     * 全域 tick 結尾呼叫。
     *
     * @param busyNanos 這個 tick 的全伺服器耗時
     * @param tickNanos 每個 tick 的間隔
     * @param scheduledEnd 全域 tick 預定結束的時間
     */
    public static void globalEnd(final long tick, final long busyNanos, final long tickNanos, final long scheduledEnd) {
        if (PluginTiers.hasQueued() && ServerTickEndEvent.getHandlerList().getRegisteredListeners().length != 0) {
            // 全域 tick 自己幾乎不花時間，剩餘時間要以比較忙的那一邊為準
            final long remaining = Math.min(scheduledEnd - System.nanoTime(), tickNanos - busyNanos);
            new ServerTickEndEvent((int)tick, busyNanos / 1.0E6, remaining).callEvent();
            RegionAccess.safepoint();
        }
    }
}
