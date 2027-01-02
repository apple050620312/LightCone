package lightcone.plugin;

import java.util.HashMap;
import java.util.Map;

/**
 * 全域區域每個 tick 停住所有區域一次，期間依序執行各外掛的同步工作。
 *
 * <p>其他區域從頭等到尾，不能只算在排第一個的外掛身上。等待先記在 {@link #OWNER}，再依那一次停住期間各自執行的時間估算分攤。
 */
public final class TickStops {

    /** 統計與診斷顯示的名稱。 */
    public static final String OWNER = "Minecraft_Tick";

    private static final Ledger LEDGER = new Ledger();

    private TickStops() {}

    /** 停住所有區域，準備執行這個 tick 的同步工作。不在區域執行緒上，或沒有啟用協調器時是 null。 */
    public static PluginCalls.Scope enter() {
        // 等待的人醒來之後才記下等了多久，所以上一次的到現在才結算
        final GateStats.Snapshot last = PluginCalls.stats(OWNER);
        if (last != null) {
            LEDGER.settle(last.blockedNanos(), last.reserveWaitNanos());
        }
        return PluginCalls.beginTick();
    }

    /** {@code owner} 在停住期間執行了這麼久。 */
    public static void ran(final String owner, final long nanos) {
        LEDGER.ran(owner, nanos);
    }

    /** 停住期間的等待，每個外掛各分攤多少。剩下的大約是等大家停下來的時間，留在 {@link #OWNER}。 */
    public static Map<String, Long> shares(final Map<String, GateStats.Snapshot> stats) {
        final GateStats.Snapshot stop = stats.get(OWNER);
        return stop == null ? Map.of() : LEDGER.shares(stop.blockedNanos(), stop.reserveWaitNanos());
    }

    /** 逐次結算。兩個參數都是開機以來的累計：大家總共等了多久，以及從要求停住到全部停下來用了多久。 */
    static final class Ledger {

        private final Map<String, Long> run = new HashMap<>();
        private final Map<String, Long> settled = new HashMap<>();
        private long blocked;
        private long stopping;

        synchronized void ran(final String owner, final long nanos) {
            this.run.merge(owner, Math.max(0L, nanos), Long::sum);
        }

        synchronized void settle(final long blocked, final long stopping) {
            this.addPending(this.settled, blocked, stopping);
            this.run.clear();
            this.blocked = blocked;
            this.stopping = stopping;
        }

        synchronized Map<String, Long> shares(final long blocked, final long stopping) {
            final Map<String, Long> ret = new HashMap<>(this.settled);
            this.addPending(ret, blocked, stopping);
            return ret;
        }

        private void addPending(final Map<String, Long> to, final long blocked, final long stopping) {
            final long waited = Math.max(0L, blocked - this.blocked);
            final long total = Math.max(0L, stopping - this.stopping) + this.run.values().stream().mapToLong(Long::longValue).sum();
            if (waited > 0L && total > 0L) {
                this.run.forEach((owner, nanos) -> to.merge(owner, (long)((double)waited * nanos / total), Long::sum));
            }
        }
    }
}
