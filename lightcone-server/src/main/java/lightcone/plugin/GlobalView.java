package lightcone.plugin;

import io.papermc.paper.threadedregions.TickRegionScheduler.RegionScheduleHandle;
import lightcone.config.LightConeConfig;
import lightcone.metrics.Metrics;

/** 排隊執行的外掛以為只有一個主執行緒，查詢 TPS 與 tick 耗時時看到全伺服器的數值。 */
public final class GlobalView {

    private GlobalView() {}

    /** 不在任何區域時也能查詢，得到全伺服器的數值。 */
    public static boolean isServerWide() {
        return LightConeConfig.get().plugins.serverWideTps();
    }

    /**
     * @return 要顯示哪個區域的數值；全伺服器時是 null
     * @throws UnsupportedOperationException 設定關閉而且不在任何區域，和 Folia 相同
     */
    public static RegionScheduleHandle region() {
        if (isServerWide()) {
            return PluginCalls.usesGlobalTick() ? null : Metrics.visibleRegion();
        }
        final RegionScheduleHandle current = Metrics.currentHandle();
        if (current == null) {
            throw new UnsupportedOperationException("Not on any region");
        }
        return current;
    }
}
