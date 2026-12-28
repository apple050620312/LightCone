package lightcone.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import lightcone.schedule.RegionPlacement.Plan;
import lightcone.schedule.RegionPlacement.Threads;
import org.junit.jupiter.api.Test;

final class RegionPlacementTest {

    private static Map<Long, Double> loads(final double... values) {
        final Map<Long, Double> ret = new HashMap<>();
        for (int i = 0; i < values.length; ++i) {
            ret.put((long)i, values[i]);
        }
        return ret;
    }

    /** 把重要的保證集中在一處，隨機測試每一次都檢查。 */
    private static void check(final Plan plan, final boolean lastFree, final int count, final Collection<Long> regions) {
        final Map<Integer, Integer> perThread = new HashMap<>();
        plan.homes().forEach((region, thread) -> {
            assertTrue(plan.heavy().contains(region), "只有重的區域可以固定");
            assertTrue(thread >= 0 && thread < count - (lastFree ? 1 : 0), "固定在不存在或要空出來的執行緒：" + thread);
            perThread.merge(thread, 1, Integer::sum);
        });
        assertTrue(regions.containsAll(plan.heavy()));
        if (lastFree) {
            assertTrue(plan.heavy().size() <= count - 1);
            assertEquals(plan.heavy(), plan.homes().keySet(), "執行緒夠用時每個重的區域都要有位置");
        }
        assertEquals(java.util.stream.IntStream.range(0, count).boxed().toList(), plan.spare().stream().sorted().toList(), "每條執行緒都可以接手");
    }

    @Test
    void 重的區域分到不同的執行緒而且避開同一顆核心() {
        // 6 條執行緒，前 4 條各有自己的核心，後 2 條和前 2 條共用
        final Threads threads = new Threads(List.of(0, 1, 2, 3, 0, 1), List.of(0, 0, 1, 1, 0, 0));
        final RegionPlacement placement = new RegionPlacement(threads);
        final Plan plan = placement.update(loads(0.9, 0.8, 0.7, 0.6, 0.01, 0.02));
        assertEquals(java.util.Set.of(0L, 1L, 2L, 3L), plan.heavy());
        assertEquals(java.util.Set.of(0, 1, 2, 3), new HashSet<>(plan.homes().values()));
        // 最重的兩個不在同一組 L3
        assertNotEquals(threads.cache().get(plan.home(0L)), threads.cache().get(plan.home(1L)));
        assertTrue(placement.keepsLastFree());
    }

    @Test
    void 接手的順序避開固定的執行緒和它們的核心() {
        final Threads threads = new Threads(List.of(0, 1, 2, 3, 0, 1), List.of(0, 0, 1, 1, 0, 0));
        final Plan plan = new RegionPlacement(threads).update(loads(0.9));
        assertEquals(0, plan.home(0L));
        assertEquals(List.of(5, 3, 2, 1, 4, 0), plan.spare(), "第 4 條和最重的區域共用核心，所以排在後面");
    }

    @Test
    void 重的區域太多時每條執行緒都可以固定() {
        final RegionPlacement placement = new RegionPlacement(Threads.separate(2));
        final Plan many = placement.update(loads(0.9, 0.9, 0.9));
        assertFalse(placement.keepsLastFree());
        assertEquals(2, many.homes().size(), "放不下的不固定");
        // 變少之後要穩定一段時間才恢復，避免在邊界反覆改變
        for (int i = 1; i < RegionPlacement.SETTLE_ROUNDS; ++i) {
            placement.update(loads(0.9));
            assertFalse(placement.keepsLastFree());
        }
        placement.update(loads(0.9));
        assertTrue(placement.keepsLastFree());
    }

    @Test
    void 輕的區域合計用不多時才先執行() {
        final RegionPlacement placement = new RegionPlacement(Threads.separate(4));
        final double[] few = new double[7]; // 0.7 核，不到四條的五分之一
        java.util.Arrays.fill(few, 0.1);
        assertTrue(placement.update(loads(few)).lightFirst());
        assertTrue(placement.update(loads(0.9, 0.9, 0.9, 0.1)).lightFirst(), "重的不算");
        final double[] some = new double[10];
        java.util.Arrays.fill(some, 0.1);
        assertTrue(placement.update(loads(some)).lightFirst(), "在門檻附近不反覆改變");
        final double[] many = new double[13];
        java.util.Arrays.fill(many, 0.1);
        assertFalse(placement.update(loads(many)).lightFirst());
        assertFalse(placement.update(loads(some)).lightFirst());
        assertTrue(placement.update(loads(few)).lightFirst());
        assertTrue(placement.update(Map.of(1L, Double.NaN)).lightFirst(), "算不出負載的不影響");
    }

    @Test
    void 門檻附近不會反覆改變() {
        final RegionPlacement placement = new RegionPlacement(Threads.separate(4));
        assertTrue(placement.update(loads(0.24)).heavy().isEmpty());
        assertFalse(placement.update(loads(0.26)).heavy().isEmpty());
        assertFalse(placement.update(loads(0.16)).heavy().isEmpty());
        assertTrue(placement.update(loads(0.14)).heavy().isEmpty());
        assertTrue(placement.update(loads(0.24)).heavy().isEmpty());
    }

    @Test
    void 擠在一起時等到確定比較好才搬() {
        final RegionPlacement placement = new RegionPlacement(Threads.separate(3));
        // 三條都用上，第四個只好和別人共用
        Plan plan = placement.update(loads(0.6, 0.5, 0.45, 0.35));
        final int shared = plan.home(3L);
        final long mate = plan.homes().entrySet().stream().filter(e -> e.getKey() != 3L && e.getValue() == shared).findFirst().orElseThrow().getKey();
        // 其他區域消失，共用的兩個應該分開，但不是馬上
        final Map<Long, Double> rest = Map.of(3L, 0.35, mate, 0.45);
        int rounds = 0;
        do {
            plan = placement.update(rest);
            ++rounds;
            assertTrue(rounds < 30, "一直沒有分開");
        } while (plan.home(3L) == plan.home(mate));
        assertTrue(rounds >= RegionPlacement.BETTER_ROUNDS, "只看一次就搬");
        assertTrue(rounds >= RegionPlacement.SETTLE_ROUNDS - 1, "剛放好就搬");
    }

    @Test
    void 由最重的先挑位置() {
        final Plan plan = new RegionPlacement(Threads.separate(2)).update(loads(0.3, 0.3, 0.9, 0.3));
        assertEquals(4, plan.homes().size());
        assertEquals(1L, plan.homes().values().stream().filter(home -> home == plan.home(2L)).count(), "最重的自己用一條");
    }

    @Test
    void 需要重新分配時只搬擠在一起的() {
        final RegionPlacement placement = new RegionPlacement(Threads.separate(4));
        final Map<Long, Double> loads = loads(0.5, 0.45, 0.4, 0.35, 0.3);
        Plan plan = null;
        for (int i = 0; i <= RegionPlacement.SETTLE_ROUNDS; ++i) {
            plan = placement.update(loads);
        }
        final Plan before = plan;
        assertEquals(before.home(3L), before.home(4L));
        // 只留下擠在一起的兩個，和一個不在第一條執行緒的
        final long other = before.home(0L) == 0 ? 1L : 0L;
        loads.keySet().retainAll(java.util.Set.of(3L, 4L, other));
        for (int i = 1; i < RegionPlacement.BETTER_ROUNDS; ++i) {
            assertEquals(before.home(4L), placement.update(loads).home(4L), "只看一次就搬");
        }
        plan = placement.update(loads);
        assertNotEquals(plan.home(3L), plan.home(4L));
        assertEquals(before.home(other), plan.home(other), "沒有必要搬的不搬");
        assertTrue(before.home(3L) == plan.home(3L) || before.home(4L) == plan.home(4L), "搬一個就夠了");
    }

    @Test
    void 負載小幅波動時不搬移() {
        final Random random = new Random(7L);
        for (int run = 0; run < 200; ++run) {
            final int count = 2 + random.nextInt(24);
            final RegionPlacement placement = new RegionPlacement(Threads.separate(count));
            final double[] base = random.doubles(1 + random.nextInt(count - 1), 0.3, 1.5).toArray();
            Plan first = null;
            for (int round = 0; round < 60; ++round) {
                final double[] now = base.clone();
                for (int i = 0; i < now.length; ++i) {
                    now[i] *= 0.9 + 0.2 * random.nextDouble();
                }
                final Plan plan = placement.update(loads(now));
                if (first == null) {
                    first = plan;
                }
                assertEquals(first.homes(), plan.homes());
            }
        }
    }

    @Test
    void 任何輸入都有人執行而且不頻繁搬移() {
        final double[] odd = {Double.NaN, -1.0, 0.0, -0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MIN_VALUE, Double.MAX_VALUE, 1.0, 0.25, 0.15};
        for (long seed = 0L; seed < 3000L; ++seed) {
            final Random random = new Random(seed);
            final int count = 1 + random.nextInt(random.nextBoolean() ? 4 : 32);
            final List<Integer> core = random.ints(count, 0, count).boxed().toList();
            final List<Integer> cache = core.stream().map(c -> c % 2).toList();
            final RegionPlacement placement = new RegionPlacement(new Threads(core, cache));
            final Map<Long, Double> loads = new HashMap<>();
            final Map<Long, Integer> homes = new HashMap<>();
            final Map<Long, Integer> movedAt = new HashMap<>();
            boolean reserved = true;
            for (int round = 0; round < 40; ++round) {
                for (int i = random.nextInt(6); i > 0; --i) {
                    final long id = random.nextInt(50);
                    if (random.nextInt(4) == 0) {
                        loads.remove(id);
                    } else {
                        loads.put(id, random.nextInt(8) == 0 ? odd[random.nextInt(odd.length)] : random.nextDouble() * (random.nextBoolean() ? 0.2 : 2.0));
                    }
                }
                final Plan plan = placement.update(Map.copyOf(loads));
                final String at = "seed " + seed + " round " + round;
                try {
                    check(plan, placement.keepsLastFree(), count, loads.keySet());
                } catch (final AssertionError error) {
                    throw new AssertionError(at, error);
                }
                final int now = round;
                // 空出的執行緒改變時不得不搬，其他時候同一個區域至少隔 SETTLE_ROUNDS 次
                final boolean forced = reserved != placement.keepsLastFree();
                homes.keySet().retainAll(plan.heavy());
                movedAt.keySet().retainAll(plan.heavy());
                plan.homes().forEach((region, thread) -> {
                    final Integer before = homes.put(region, thread);
                    if (before == null || !before.equals(thread)) {
                        final Integer last = movedAt.put(region, now);
                        assertTrue(before == null || forced || last == null || now - last >= RegionPlacement.SETTLE_ROUNDS, at + " 區域 " + region + " 太快又搬");
                    }
                });
                homes.keySet().retainAll(plan.homes().keySet());
                reserved = placement.keepsLastFree();
            }
        }
    }
}
