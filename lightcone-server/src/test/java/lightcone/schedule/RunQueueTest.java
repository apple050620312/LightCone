package lightcone.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lightcone.schedule.RegionPlacement.Plan;
import org.junit.jupiter.api.Test;

final class RunQueueTest {

    private static final long MILLI = 1_000_000L;

    private static RunQueue<String> queue(final int threads, final Plan plan) {
        final RunQueue<String> queue = new RunQueue<>(threads);
        queue.setPlan(plan, 0L);
        return queue;
    }

    private static RunQueue.Entry<String> run(final RunQueue<String> queue, final int thread, final long now, final String expected) {
        final RunQueue.Entry<String> entry = queue.due(thread, now);
        assertEquals(expected, entry == null ? null : entry.task);
        if (entry != null) {
            queue.start(thread, entry, now);
        }
        return entry;
    }

    @Test
    void 取消後由下一個補上() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> first = queue.add("a", 1L, 10L, 0L);
        queue.add("b", 2L, 20L, 0L);
        assertEquals(10L, queue.sleep(0));
        assertTrue(queue.remove(first, 0L));
        assertEquals(20L, queue.sleep(0));
        run(queue, 0, 20L, "b");
    }

    @Test
    void 重的優先用固定的執行緒但沒空時立刻換別條() {
        final RunQueue<String> queue = queue(2, new Plan(Set.of(1L), Map.of(1L, 0), 2, true, List.of(1, 0)));
        final RunQueue.Entry<String> heavy = queue.add("重", 1L, 0L, 0L);
        assertNull(queue.due(1, 0L), "固定的那條會執行");
        run(queue, 0, 0L, "重");
        queue.finish(0, heavy, 50L * MILLI, 40L * MILLI);
        queue.add("輕", 2L, 40L * MILLI, 40L * MILLI);
        queue.add("輕", 3L, 40L * MILLI, 40L * MILLI);
        run(queue, 0, 40L * MILLI, "輕");
        final RunQueue.Entry<String> light = run(queue, 1, 40L * MILLI, "輕");
        queue.finish(1, light, 90L * MILLI, 41L * MILLI);
        assertEquals(50L * MILLI, queue.sleep(1), "最後一條也要接重的，而且不多等");
        run(queue, 1, 50L * MILLI, "重");
    }

    @Test
    void 等待的執行緒沒有醒來時由別條接手() {
        final RunQueue<String> queue = queue(2, new Plan(Set.of(1L), Map.of(1L, 0), 2, true, List.of(1, 0)));
        queue.add("重", 1L, MILLI, 0L);
        assertNull(queue.due(1, MILLI));
        assertNull(queue.due(1, MILLI + RunQueue.TAKE_OVER_NANOS - 1L));
        run(queue, 1, MILLI + RunQueue.TAKE_OVER_NANOS, "重");
        assertNull(queue.due(0, 2L * MILLI));
        assertEquals(RunQueue.NEVER, queue.sleep(0));
    }

    @Test
    void 接手之後自己原本等的由別條補上() {
        final RunQueue<String> queue = queue(2, new Plan(Set.of(1L), Map.of(1L, 0), 2, true, List.of(1, 0)));
        queue.add("重", 1L, MILLI, 0L);
        queue.add("輕", 2L, 50L * MILLI, 0L);
        assertEquals(MILLI, queue.sleep(0));
        assertEquals(50L * MILLI, queue.sleep(1));
        run(queue, 1, MILLI + RunQueue.TAKE_OVER_NANOS, "重"); // 第 0 條一直沒有醒來
        assertEquals(50L * MILLI, queue.sleep(0));
        run(queue, 0, 50L * MILLI, "輕");
    }

    @Test
    void 比等待中的更早到期就叫醒執行緒() {
        final RunQueue<String> queue = queue(2, Plan.none(2));
        queue.add("a", 1L, 10L, 0L);
        queue.sleep(0);
        queue.sleep(1);
        queue.add("b", 2L, 5L, 0L);
        final BitSet wakes = new BitSet();
        queue.drainWakes(RegionPlacement.NONE, wakes);
        assertTrue(wakes.stream().anyMatch(thread -> queue.sleep(thread) == 5L));
        queue.drainWakes(RegionPlacement.NONE, wakes);
        assertTrue(wakes.isEmpty(), "只叫一次");
    }

    @Test
    void 排隊時輕的先執行但重的不會一直等() {
        final RunQueue<String> queue = queue(1, new Plan(Set.of(1L), Map.of(), 1, true, List.of(0)));
        queue.add("重", 1L, 0L, 0L);
        long now = 5L * MILLI;
        queue.add("輕", 2L, now, now);
        run(queue, 0, now, "輕");
        // 一直有剛到期的輕的區域
        int light = 1;
        while (true) {
            now += MILLI;
            queue.finish(0, null, 0L, now);
            queue.add("輕", 100L + light, now, now);
            final RunQueue.Entry<String> next = queue.due(0, now);
            queue.start(0, next, now);
            if (!"輕".equals(next.task)) {
                break;
            }
            assertTrue(++light < 1000, "重的一直輪不到");
        }
        assertEquals(RunQueue.LIGHT_NANOS, now, "最多讓這麼久");
    }

    @Test
    void 輕的區域占得多時不提前() {
        final RunQueue<String> queue = queue(1, new Plan(Set.of(1L), Map.of(), 1, false, List.of(0)));
        queue.add("重", 1L, 0L, 0L);
        queue.add("輕", 2L, 1L, 0L);
        run(queue, 0, 1L, "重");
    }

    @Test
    void 由上次開始的時間排而不是做完的時間() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> slow = queue.add("慢", 1L, 0L, 0L);
        run(queue, 0, 0L, "慢");
        queue.add("新", 2L, 60L * MILLI, 60L * MILLI); // 當作 10 開始
        queue.finish(0, slow, 65L * MILLI, 65L * MILLI); // 0 開始
        run(queue, 0, 65L * MILLI, "慢");
    }

    @Test
    void 輪到了卻沒有開始tick時不會排到後面() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> global = queue.add("全域", 1L, 0L, 0L); // 當作 -50 開始
        queue.add("區域", 2L, 10L * MILLI, 0L); // 當作 -40 開始
        run(queue, 0, 0L, "全域");
        queue.yielded(global);
        queue.finish(0, global, 1L * MILLI, 0L);
        run(queue, 0, 20L * MILLI, "全域");
    }

    @Test
    void 全域區域讓別人先走的那次不算用掉的時間() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> global = queue.add("全域", RunQueue.GLOBAL, 0L, 0L);
        run(queue, 0, 0L, "全域");
        queue.finish(0, global, 50L * MILLI, 2L * MILLI);
        queue.add("區域", 2L, 10L * MILLI, 10L * MILLI); // 當作 -40 開始，照一般的順序會先輪到
        run(queue, 0, 50L * MILLI, "全域");
        queue.yielded(global);
        queue.finish(0, global, 51L * MILLI, 50L * MILLI);
        run(queue, 0, 51L * MILLI, "全域"); // 上一次真的執行只用了 2 毫秒
    }

    @Test
    void 全域區域很快就做完時先執行() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> global = queue.add("全域", RunQueue.GLOBAL, 0L, 0L);
        run(queue, 0, 0L, "全域");
        final RunQueue.Entry<String> region = queue.add("區域", 2L, 0L, 0L); // 當作 -50 開始，照一般的順序會先輪到
        queue.finish(0, global, 50L * MILLI, 2L * MILLI);
        run(queue, 0, 2L * MILLI, "區域");
        queue.add("等著的", 3L, 10L * MILLI, 10L * MILLI);
        queue.finish(0, region, 60L * MILLI, 60L * MILLI);
        run(queue, 0, 60L * MILLI, "全域");
        queue.finish(0, global, 110L * MILLI, 73L * MILLI); // 這次用了 13 毫秒，超過 50 毫秒的四分之一
        run(queue, 0, 110L * MILLI, "等著的");
    }

    @Test
    void 全域區域讓給別人的那次不算用掉的時間() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> global = queue.add("全域", RunQueue.GLOBAL, 0L, 0L);
        run(queue, 0, 0L, "全域");
        queue.finish(0, global, 50L * MILLI, 40L * MILLI);
        run(queue, 0, 50L * MILLI, "全域");
        queue.yielded(global);
        queue.finish(0, global, 51L * MILLI, 50L * MILLI);
        queue.add("等著的", 3L, 45L * MILLI, 50L * MILLI); // 當作 -5 開始，全域是 0
        run(queue, 0, 51L * MILLI, "等著的");
    }

    @Test
    void 全域區域衝刺時不擠掉別人() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> global = queue.add("全域", RunQueue.GLOBAL, 0L, 0L);
        queue.add("區域", 2L, 0L, 0L);
        run(queue, 0, 0L, "全域");
        queue.finish(0, global, MILLI, MILLI); // 一做完就到期
        run(queue, 0, MILLI, "區域");
    }

    @Test
    void 等了一秒以上的區域排在全域區域前面() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        queue.add("區域", 2L, 0L, 0L);
        queue.add("全域", RunQueue.GLOBAL, 1_100L * MILLI, 0L);
        run(queue, 0, 1_100L * MILLI, "區域");
    }

    @Test
    void 很久的區域提前的時間有上限() {
        final RunQueue<String> queue = queue(1, Plan.none(1));
        final RunQueue.Entry<String> slow = queue.add("很慢", 1L, 0L, 0L);
        run(queue, 0, 0L, "很慢");
        final long end = 1000L * MILLI;
        queue.add("早", 2L, end + 50L * MILLI - RunQueue.ADVANCE_NANOS - 1L, end); // 還沒執行過，當作早 50 毫秒開始
        queue.finish(0, slow, end, end);
        run(queue, 0, end, "早");
    }
}
