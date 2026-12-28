package lightcone.cpu;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lightcone.config.LightConeConfig;
import lightcone.cpu.ThreadTimes.Kind;
import lightcone.cpu.ThreadTimes.Usage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** 狀態指令顯示的處理器摘要。 */
public final class CpuStatus {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 等待超過執行的這個比例，而且不只是零星的喚醒延遲。 */
    private static final double HIGH_WAIT = 0.1;
    private static final double MIN_WAITING = 0.5;

    /** @param crowded 執行區域的執行緒常常等不到 CPU */
    public record Summary(String text, boolean crowded) {}

    /** 只在第一次查詢時讀取。 */
    private static final class Machine {
        static final CpuTopology TOPOLOGY = load();

        private static CpuTopology load() {
            if (!System.getProperty("os.name").equals("Linux")) {
                return null;
            }
            try {
                return CpuTopology.read(path -> {
                    try {
                        return Files.readString(Path.of(path));
                    } catch (final IOException ex) {
                        return null;
                    }
                });
            } catch (final IOException ex) {
                LOGGER.warn("無法取得處理器的核心分布：{}", ex.getMessage());
                return null;
            }
        }
    }

    private CpuStatus() {}

    /** 不支援的系統上是 {@code null}。 */
    public static CpuTopology topology() {
        return Machine.TOPOLOGY;
    }

    /** 處理器的功能都關閉時是 {@code null}，沒有資料可以顯示。 */
    public static @Nullable Summary summary() {
        if (!LightConeConfig.get().cpu.measuresThreads()) {
            return null;
        }
        final StringBuilder text = new StringBuilder();
        final CpuTopology topology = topology();
        if (topology == null) {
            text.append("核心分布未知");
        } else {
            text.append(topology.cores().size()).append(" 核 ").append(topology.cpuCount()).append(" 緒、")
                .append(topology.cacheCount() == 0 ? "L3 未知" : topology.cacheCount() + " 組 L3");
        }
        final Map<Kind, Usage> usage = ThreadTimes.sinceLastQuery();
        append(text, "區域執行緒", usage.get(Kind.REGION));
        append(text, "輔助執行緒", usage.get(Kind.HELPER));
        append(text, "處理 tick 之間工作的執行緒", usage.get(Kind.TASKS));

        double most = 0.0;
        String where = null;
        for (final ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
            final List<ThreadedRegion<TickRegionData, TickRegionSectionData>> regions = new ArrayList<>();
            level.regioniser.computeForAllRegions(regions::add);
            for (final ThreadedRegion<TickRegionData, TickRegionSectionData> region : regions) {
                final RegionLoad load = region.getData().lightcone$load;
                final double cores = load == null ? 0.0 : load.cores();
                final ChunkPos center = cores > most ? region.getCenterChunk() : null;
                if (center != null) {
                    most = cores;
                    where = level.getWorld().getName() + " (" + center.getMiddleBlockX() + ", " + center.getMiddleBlockZ() + ")";
                }
            }
        }
        if (where != null) {
            text.append("；最重的區域 ").append(percent(most)).append("，在 ").append(where);
        }
        final String affinity = CpuAffinity.status();
        if (affinity != null) {
            text.append("；").append(affinity);
        }
        final Usage region = usage.get(Kind.REGION);
        return new Summary(text.toString(), region != null && region.waiting() > Math.max(MIN_WAITING, region.cores() * HIGH_WAIT));
    }

    private static void append(final StringBuilder text, final String name, final Usage usage) {
        if (usage != null) {
            text.append("；").append(name).append(' ').append(usage.threads()).append(" 條，用掉 ")
                .append(String.format(Locale.ROOT, "%.2f 核，平均 %.2f 條在等 CPU", usage.cores(), usage.waiting()));
        }
    }

    private static String percent(final double share) {
        return String.format(Locale.ROOT, "%.1f%%", share * 100.0);
    }
}
