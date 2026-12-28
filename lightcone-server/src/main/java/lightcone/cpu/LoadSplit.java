package lightcone.cpu;

import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import java.util.Collection;

/** 區域分割時估計各自的負載，不必等幾秒才知道哪一個比較重。 */
public final class LoadSplit {

    private LoadSplit() {}

    /** 必須在世界資料分好之後呼叫，這時分割前後的區域都還不能執行。 */
    public static void split(final TickRegionData whole, final Collection<ThreadedRegion<TickRegionData, TickRegionSectionData>> into) {
        if (whole.lightcone$load == null) {
            return;
        }
        double total = 0.0;
        for (final ThreadedRegion<TickRegionData, TickRegionSectionData> region : into) {
            total += weight(region);
        }
        for (final ThreadedRegion<TickRegionData, TickRegionSectionData> region : into) {
            final RegionLoad load = region.getData().lightcone$load;
            if (load != null) {
                load.splitFrom(whole.lightcone$load, weight(region) / total);
            }
        }
    }

    /** 實體通常比區塊重；加一讓空的區域也有值。停放的區塊與實體不執行，幾乎不用 CPU，所以不算。 */
    private static double weight(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        final RegionizedWorldData data = region.getData().lightcone$worldData();
        return 1.0 + data.getEntityCount() + 0.1 * data.getChunkCount();
    }
}
