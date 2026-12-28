package lightcone.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class RegionLoadTest {

    private static final long MILLI = 1_000_000L;
    private static final long INTERVAL = 50L * MILLI;

    private static RegionLoad steady(final long cpuMillis, final int ticks) {
        final RegionLoad load = new RegionLoad();
        for (int i = 0; i < ticks; ++i) {
            load.tick(cpuMillis * MILLI, INTERVAL);
        }
        return load;
    }

    @Test
    void 固定的負載() {
        assertEquals(0.0, new RegionLoad().cores());
        assertEquals(0.2, steady(10L, 1).cores(), 1e-9);
        assertEquals(0.2, steady(10L, 500).cores(), 1e-9);
        assertEquals(2.0, steady(100L, 500).cores(), 1e-9, "追不上時要看得出差多少");
    }

    @Test
    void 幾秒內跟上改變但不受單一tick影響() {
        final RegionLoad load = steady(10L, 200);
        load.tick(100L * MILLI, INTERVAL);
        assertTrue(load.cores() < 0.25, "單一慢的 tick：" + load.cores());
        for (int i = 0; i < 20 * 15; ++i) {
            load.tick(40L * MILLI, INTERVAL);
        }
        assertEquals(0.8, load.cores(), 0.05);
    }

    @Test
    void 剛建立時第一個慢的tick很快就被沖淡() {
        final RegionLoad load = new RegionLoad();
        load.tick(200L * MILLI, INTERVAL);
        for (int i = 0; i < 40; ++i) {
            load.tick(5L * MILLI, INTERVAL);
        }
        assertTrue(load.cores() < 0.5, "兩秒後：" + load.cores());
    }

    @Test
    void 合併相加而分割依比例() {
        final RegionLoad whole = steady(10L, 200);
        whole.merge(steady(30L, 200));
        assertEquals(0.8, whole.cores(), 1e-9);
        final RegionLoad part = new RegionLoad();
        part.splitFrom(whole, 0.25);
        assertEquals(0.2, part.cores(), 1e-9);
        for (int i = 0; i < 40; ++i) {
            part.tick(30L * MILLI, INTERVAL);
        }
        assertEquals(0.6, part.cores(), 0.1, "估計錯誤時很快就修正");
    }

    @Test
    void 奇怪的輸入不會破壞結果() {
        final RegionLoad load = new RegionLoad();
        load.tick(-5L, 0L);
        load.tick(MILLI, -1L);
        load.tick(Long.MAX_VALUE, 1L);
        assertTrue(Double.isFinite(load.cores()) && load.cores() >= 0.0);
    }
}
