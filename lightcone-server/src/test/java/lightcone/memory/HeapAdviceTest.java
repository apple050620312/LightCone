package lightcone.memory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class HeapAdviceTest {

    private static final long GB = 1L << 30;

    @Test
    void 執行中才向作業系統要記憶體時提醒() {
        assertEquals("""
            這台伺服器使用 ZGC，而且 -Xms（8 GB）小於 -Xmx（72 GB），執行中會陸續向作業系統要記憶體。同時有效能取樣工具時，Java 可能誤以為\
            記憶體不夠，把上限調低到重開為止。主機記憶體足夠時，建議把 -Xms 設成和 -Xmx 一樣。不想看到這行提醒，就把 config/lightcone.yml 的 \
            memory.heap-advice 改成 false""", HeapAdvice.of(new HeapAdvice.Heap(true, true, true, 8 * GB, 72 * GB)));
    }

    @Test
    void 不到一GB時用MB() {
        final String advice = HeapAdvice.of(new HeapAdvice.Heap(true, true, true, 512L << 20, 5 * GB / 2));
        assertNotNull(advice);
        assertEquals(true, advice.contains("-Xms（512 MB）小於 -Xmx（2560 MB）"), advice);
    }

    @Test
    void 啟動時就拿好全部記憶體時不提醒() {
        assertNull(HeapAdvice.of(new HeapAdvice.Heap(true, true, true, 72 * GB, 72 * GB)));
    }

    @Test
    void 不會遇到這個問題的環境不提醒() {
        assertNull(HeapAdvice.of(new HeapAdvice.Heap(false, true, true, 8 * GB, 72 * GB)), "不是 Linux");
        assertNull(HeapAdvice.of(new HeapAdvice.Heap(true, false, true, 8 * GB, 72 * GB)), "不是 ZGC");
    }

    @Test
    void 上限不是使用者設定的就不提醒() {
        assertNull(HeapAdvice.of(new HeapAdvice.Heap(true, true, false, 1 * GB, 16 * GB)));
    }

    @Test
    void 讀得到這個程序自己的設定() {
        final HeapAdvice.Heap heap = HeapAdvice.read();
        assertNotNull(heap);
        assertEquals(System.getProperty("os.name").equals("Linux"), heap.linux());
        assertEquals(true, heap.max() >= heap.initial() && heap.initial() > 0, heap.toString());
    }
}
