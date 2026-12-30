package lightcone.memory;

import com.mojang.logging.LogUtils;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;
import java.lang.management.ManagementFactory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * 啟動時提醒容易讓堆積上限被調低的設定。
 *
 * <p>ZGC 在 Linux 上向作業系統要記憶體時，如果一直被效能取樣工具的訊號打斷，會當成要不到，把堆積上限調低，直到重開才會恢復。
 * 啟動時就把記憶體全部拿好，執行中不用再要，就不會遇到。
 */
public final class HeapAdvice {

    private static final Logger LOGGER = LogUtils.getLogger();

    private HeapAdvice() {}

    /** @param chosen 上限是不是使用者自己設定的，不是 Java 依主機記憶體算出來的 */
    record Heap(boolean linux, boolean zgc, boolean chosen, long initial, long max) {}

    /** 讀完設定之後呼叫。 */
    public static void announce() {
        final Heap heap = read();
        final String advice = heap == null ? null : of(heap);
        if (advice != null) {
            LOGGER.info(advice);
        }
    }

    /** @return 不需要提醒時是 null */
    static @Nullable String of(final Heap heap) {
        if (!heap.linux || !heap.zgc || !heap.chosen || heap.initial >= heap.max) {
            return null;
        }
        return "這台伺服器使用 ZGC，而且 -Xms（" + size(heap.initial) + "）小於 -Xmx（" + size(heap.max) + "），執行中會陸續向作業系統要記憶體。"
            + "同時有效能取樣工具時，Java 可能誤以為記憶體不夠，把上限調低到重開為止。主機記憶體足夠時，建議把 -Xms 設成和 -Xmx 一樣。"
            + "不想看到這行提醒，就把 config/lightcone.yml 的 memory.heap-advice 改成 false";
    }

    private static String size(final long bytes) {
        final long gb = 1L << 30;
        return bytes % gb == 0 ? bytes / gb + " GB" : (bytes >> 20) + " MB";
    }

    /** @return 這個 Java 不提供這些資料時是 null */
    static @Nullable Heap read() {
        try {
            final HotSpotDiagnosticMXBean vm = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (vm == null) {
                return null;
            }
            final VMOption max = vm.getVMOption("MaxHeapSize");
            final boolean chosen = max.getOrigin() != VMOption.Origin.DEFAULT && max.getOrigin() != VMOption.Origin.ERGONOMIC;
            return new Heap(System.getProperty("os.name").equals("Linux"), Boolean.parseBoolean(vm.getVMOption("UseZGC").getValue()), chosen,
                Long.parseLong(vm.getVMOption("InitialHeapSize").getValue()), Long.parseLong(max.getValue()));
        } catch (final IllegalArgumentException ex) { // 沒有其中一個選項
            LOGGER.debug("Cannot read heap options", ex);
            return null;
        }
    }
}
