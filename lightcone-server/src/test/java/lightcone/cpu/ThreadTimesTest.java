package lightcone.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import lightcone.cpu.ThreadTimes.Kind;
import lightcone.cpu.ThreadTimes.Sampler;
import lightcone.cpu.ThreadTimes.Times;
import lightcone.cpu.ThreadTimes.Tracked;
import lightcone.cpu.ThreadTimes.Usage;
import org.junit.jupiter.api.Test;

final class ThreadTimesTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void 解析schedstat() {
        assertEquals(new Times(1234567890L, 456789L), ThreadTimes.parse("1234567890 456789 1024\n"));
        assertNull(ThreadTimes.parse(""));
        assertNull(ThreadTimes.parse("123"));
        assertNull(ThreadTimes.parse("a b c"));
    }

    @Test
    void 計算兩次之間的使用量() {
        final Map<Long, Tracked> threads = new HashMap<>(Map.of(10L, new Tracked(Kind.REGION, 0), 11L, new Tracked(Kind.REGION, 1), 12L, new Tracked(Kind.HELPER, 0)));
        final Map<Long, Times> times = new HashMap<>(Map.of(10L, new Times(SECOND, 0L), 11L, new Times(SECOND, 0L), 12L, new Times(0L, 0L)));
        final Sampler sampler = new Sampler(0L);
        assertEquals(new Usage(2, 1.0, 0.0), sampler.sample(2L * SECOND, threads, times::get).get(Kind.REGION));

        // 之後 4 秒：一條用 3 秒，另一條用 1 秒並等了 1 秒；輔助執行緒沒有動
        times.put(10L, new Times(4L * SECOND, 0L));
        times.put(11L, new Times(2L * SECOND, SECOND));
        final Map<Kind, Usage> usage = sampler.sample(6L * SECOND, threads, times::get);
        assertEquals(new Usage(2, 1.0, 0.25), usage.get(Kind.REGION));
        assertEquals(new Usage(1, 0.0, 0.0), usage.get(Kind.HELPER));
    }

    @Test
    void 執行緒結束或編號重複使用時不會算出負數() {
        final Map<Long, Times> times = new HashMap<>(Map.of(1L, new Times(5L * SECOND, 5L * SECOND), 2L, new Times(5L * SECOND, 0L)));
        final Map<Long, Tracked> threads = Map.of(1L, new Tracked(Kind.REGION, 0), 2L, new Tracked(Kind.REGION, 1));
        final Sampler sampler = new Sampler(0L);
        sampler.sample(SECOND, threads, times::get);
        times.put(1L, new Times(SECOND / 2L, SECOND / 2L));
        times.remove(2L);
        assertEquals(new Usage(1, 0.5, 0.5), sampler.sample(2L * SECOND, threads, times::get).get(Kind.REGION));
    }

    @Test
    void 設定都關閉時只執行不登記() {
        final Object[] current = {this};
        ThreadTimes.track(Kind.REGION, 3, () -> current[0] = ThreadTimes.current());
        assertNull(current[0]);
        assertNull(RegionLoad.create());
        assertNull(CpuStatus.summary());
    }

    @Test
    void 再次登記時改用新的種類() {
        final Tracked[] current = new Tracked[1];
        ThreadTimes.register(Kind.REGION, 8, () -> ThreadTimes.register(Kind.TASKS, 0, () -> current[0] = ThreadTimes.current()));
        assertEquals(new Tracked(Kind.TASKS, 0), current[0]);
    }

    @Test
    void 處理tick之間工作的執行緒不綁定() {
        final Map<Long, Tracked> threads = Map.of(1L, new Tracked(Kind.REGION, 0), 2L, new Tracked(Kind.HELPER, 0), 3L, new Tracked(Kind.TASKS, 0));
        assertEquals(Set.of(1L, 2L), ThreadTimes.bindable(threads).keySet());
    }

    @Test
    void 不支援的系統上照常執行() {
        final boolean[] ran = new boolean[1];
        ThreadTimes.register(Kind.REGION, 3, () -> ran[0] = ThreadTimes.current().index() == 3);
        assertTrue(ran[0]);
    }
}
