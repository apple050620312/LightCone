package lightcone.cpu;

import ca.spottedleaf.moonrise.common.util.MoonriseConstants;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import lightcone.cpu.BindingLayout.Range;
import lightcone.cpu.ThreadTimes.Kind;
import lightcone.cpu.ThreadTimes.Tracked;
import lightcone.schedule.RegionPlacement.Threads;
import org.slf4j.Logger;

/**
 * 把區域執行緒與輔助執行緒限制在一部分處理器（設定 {@code cpu.affinity}）。
 *
 * <p>只綁自己的這兩種執行緒，也只使用這個程序原本就可以使用的處理器。任何一步做不到都照沒有綁定繼續執行。
 */
public final class CpuAffinity {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long CHECK_NANOS = 1_000_000_000L;
    private static final int PROCESSORS = Runtime.getRuntime().availableProcessors();

    public enum Mode {
        /** 由作業系統安排，與 Folia 相同。 */
        OFF,
        L3,
        CORE,
        /** 有兩組以上的 L3 時用 {@link #L3}，否則不綁定。 */
        AUTO
    }

    private static volatile BindingLayout layout;
    private static volatile AffinityGuard guard;

    private CpuAffinity() {}

    /**
     * 建立區域執行緒之前由主執行緒呼叫一次。
     *
     * @return 每條區域執行緒會在哪顆核心、哪組 L3；沒有綁定時視為各自獨立
     */
    public static Threads prepare(final Mode mode, final int regionThreads) {
        if (mode == Mode.OFF || guard != null) {
            return Threads.separate(regionThreads);
        }
        try {
            final CpuTopology topology = CpuStatus.topology();
            final String refusal = MoonriseConstants.NUMA_ENABLE ? "已經啟用 NUMA 綁定" : refusal(mode, System.getProperty("os.name"), readOrEmpty("/proc/cpuinfo"), topology);
            if (refusal != null) {
                LOGGER.info("cpu.affinity 沒有作用：{}。執行緒由作業系統安排", refusal);
                return Threads.separate(regionThreads);
            }
            // 這兩個共用的執行緒池由第一個使用的執行緒決定大小，綁定之後才建立會變得很小
            ForkJoinPool.commonPool();
            Thread.ofVirtual().unstarted(() -> {});

            final BindingLayout created = BindingLayout.create(topology, mode == Mode.CORE ? Range.CORE : Range.L3, regionThreads);
            final BitSet all = new BitSet();
            created.groupMasks().forEach(all::or);
            final AffinityGuard started = new AffinityGuard(created, all, new LinuxBinder(), ThreadTimes::bindable, CpuAffinity::everyThread, ThreadTimes::read,
                message -> LOGGER.warn("{}", message));
            layout = created;
            guard = started;
            final Thread thread = new Thread(() -> run(started, () -> LOGGER.info("區域執行緒已綁定到{}：{} 組 L3、{} 顆核心",
                mode == Mode.CORE ? "各自的核心" : "同一組 L3", topology.cacheCount(), topology.cores().size())), "LightCone CPU Affinity");
            thread.setDaemon(true);
            thread.start();
            return new Threads(created.regionCores(), created.regionGroups());
        } catch (final RuntimeException | LinkageError ex) {
            LOGGER.warn("cpu.affinity 沒有作用，執行緒由作業系統安排", ex);
            return Threads.separate(regionThreads);
        }
    }

    /** 不綁定的原因；可以綁定時是 {@code null}。 */
    static String refusal(final Mode mode, final String system, final String cpuInfo, final CpuTopology topology) {
        if (!system.equals("Linux")) {
            return "只支援 Linux";
        }
        if (cpuInfo.lines().anyMatch(line -> line.startsWith("flags") && (line + " ").contains(" hypervisor "))) {
            return "這是虛擬機，看到的核心分布不一定是真的";
        }
        if (topology == null) {
            return "讀不到處理器的核心分布";
        }
        if (topology.cores().stream().anyMatch(core -> core.cache() == CpuTopology.UNKNOWN)) {
            return "讀不到哪些核心共用 L3";
        }
        if (mode != Mode.CORE && topology.cacheCount() < 2) {
            return "可以使用的核心都在同一組 L3，綁定不會有差別";
        }
        return null;
    }

    /** @param bound 第一次真的綁定成功時執行 */
    private static void run(final AffinityGuard guard, final Runnable bound) {
        long last = System.nanoTime();
        boolean announced = false;
        while (guard == CpuAffinity.guard) {
            LockSupport.parkNanos(CHECK_NANOS);
            final long now = System.nanoTime();
            if (now - last < CHECK_NANOS / 2L) {
                continue;
            }
            try {
                guard.step(now - last);
                if (!announced && guard.isActive() && guard.hasBound()) {
                    announced = true;
                    bound.run();
                }
            } catch (final RuntimeException ex) {
                LOGGER.error("檢查核心綁定時發生錯誤，已停用綁定", ex);
                stop();
            }
            last = now;
        }
    }

    /** 停止伺服器時還原全部的執行緒。 */
    public static void stop() {
        final AffinityGuard current = guard;
        if (current != null) {
            guard = null;
            layout = null;
            current.close();
        }
    }

    /** 第幾條輔助執行緒屬於哪一組 L3；沒有綁定時都是同一組。 */
    public static int helperGroup(final int helper) {
        final BindingLayout current = layout;
        return current == null ? 0 : current.helperGroup(helper);
    }

    /** 目前的區域執行緒屬於哪一組 L3；不需要限制輔助執行緒時是 -1。 */
    public static int currentGroup() {
        final BindingLayout current = layout;
        final AffinityGuard binding = guard;
        final Tracked thread = current == null || binding == null || !binding.isActive() ? null : ThreadTimes.current();
        return thread == null || thread.kind() != Kind.REGION ? -1 : current.regionGroup(thread.index());
    }

    /** 取代外掛對 {@link Runtime#availableProcessors} 的呼叫。綁定的執行緒問到的只有自己的範圍，不是整個伺服器的。 */
    public static int availableProcessors(final Runtime runtime) {
        return layout == null ? runtime.availableProcessors() : PROCESSORS;
    }

    static boolean isUsed() {
        return layout != null;
    }

    /** 給狀態指令顯示；設定關閉時是 {@code null}。 */
    static String status() {
        final AffinityGuard current = guard;
        if (current == null) {
            return null;
        }
        return current.isActive() ? current.hasBound() ? "已綁定核心" : "還沒有綁定核心" : "核心綁定已解除（" + current.releasedBecause() + "）";
    }

    private static Collection<Long> everyThread() {
        final List<Long> ret = new ArrayList<>();
        try (Stream<Path> threads = Files.list(Path.of("/proc/self/task"))) {
            threads.forEach(path -> ret.add(Long.parseLong(path.getFileName().toString())));
        } catch (final IOException ex) {
            LOGGER.debug("無法列出執行緒", ex);
        }
        return ret;
    }

    private static String readOrEmpty(final String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (final IOException ex) {
            return "";
        }
    }
}
