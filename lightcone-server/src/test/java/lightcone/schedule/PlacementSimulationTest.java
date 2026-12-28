package lightcone.schedule;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import lightcone.schedule.RegionPlacement.Plan;
import lightcone.schedule.RegionPlacement.Threads;
import org.junit.jupiter.api.Test;

/** 用模擬時間執行分配結果，和「最早到期的先執行、不分執行緒」比較。只驗證排隊的規則，不能代表實際效能。 */
final class PlacementSimulationTest {

    private static final long MILLI = 1_000_000L;
    private static final long INTERVAL = 50L * MILLI;

    private static final class Region {
        final long id;
        final long work;
        long deadline;
        boolean running;
        int ticks;
        long worstLate;
        /** 最近一次晚多久開始。 */
        long lastLate;
        /** 同時開啟錯開 tick 時才有。 */
        TickSpacing spacing;
        long started;
        long shifted;

        Region(final long id, final long work, final long deadline) {
            this.id = id;
            this.work = work;
            this.deadline = deadline;
        }
    }

    private static Region[] simulate(final Plan plan, final long[] work, final long[] offset, final long duration) {
        return simulate(plan, work, offset, duration, null);
    }

    /** @param load 同時錯開各區域的 tick；{@code null} 代表不錯開 */
    private static Region[] simulate(final Plan plan, final long[] work, final long[] offset, final long duration, final TickSpacing.Load load) {
        final Region[] regions = IntStream.range(0, work.length).mapToObj(i -> new Region(i, work[i], offset[i])).toArray(Region[]::new);
        final int threads = plan.threads();
        final RunQueue<Region> queue = new RunQueue<>(threads);
        queue.setPlan(plan, 0L);
        for (final Region region : regions) {
            region.spacing = load == null ? null : new TickSpacing(load);
            queue.add(region, region.id, region.deadline, 0L);
        }
        final List<RunQueue.Entry<Region>> running = new java.util.ArrayList<>(java.util.Collections.nCopies(threads, null));
        final long[] until = new long[threads]; // 正在執行時是結束的時間，否則是睡醒的時間
        final BitSet wakes = new BitSet();
        for (long now = 0L; now < duration; ) {
            boolean changed;
            do {
                changed = false;
                for (int thread = 0; thread < threads; ++thread) {
                    if (until[thread] > now) {
                        continue;
                    }
                    final RunQueue.Entry<Region> done = running.get(thread);
                    if (done != null) {
                        done.task.running = false;
                        ++done.task.ticks;
                        long ideal = done.task.deadline + INTERVAL;
                        final long shift = load == null ? 0L : done.task.spacing.end(done.task.started, now, INTERVAL);
                        if (shift != 0L && ideal > now) { // 已經落後的不挪
                            ideal += shift;
                            done.task.shifted += shift;
                        }
                        done.task.deadline = Math.max(now, ideal);
                        running.set(thread, null);
                        queue.finish(thread, done, done.task.deadline, now);
                        queue.drainWakes(thread, wakes);
                        wakes.stream().forEach(other -> until[other] = Long.MIN_VALUE); // 立刻重新檢查
                        changed |= !wakes.isEmpty();
                    }
                    final RunQueue.Entry<Region> next = queue.due(thread, now);
                    if (next == null) {
                        until[thread] = queue.sleep(thread);
                        continue;
                    }
                    changed = true;
                    queue.start(thread, next, now);
                    assertTrue(!next.task.running, "同一個區域同時執行兩次");
                    assertTrue(now >= next.task.deadline, "還沒到時間就執行");
                    next.task.running = true;
                    next.task.started = now;
                    next.task.lastLate = now - next.task.deadline;
                    if (load != null) {
                        next.task.spacing.begin();
                    }
                    next.task.worstLate = Math.max(next.task.worstLate, now - next.task.deadline);
                    running.set(thread, next);
                    until[thread] = now + next.task.work;
                }
            } while (changed);

            final BitSet idle = new BitSet();
            long next = Long.MAX_VALUE;
            for (int thread = 0; thread < threads; ++thread) {
                next = Math.min(next, until[thread]);
                idle.set(thread, running.get(thread) == null);
            }
            for (final Region region : regions) {
                if (region.running || now < region.deadline) {
                    continue;
                }
                region.worstLate = Math.max(region.worstLate, now - region.deadline);
                assertTrue(idle.isEmpty(), "有執行緒閒置，到期的區域卻沒人執行");
            }
            assertTrue(next > now, "時間沒有前進");
            now = next;
        }
        return regions;
    }

    /** 原本的排程：有空的執行緒就執行最早到期的。 */
    private static Region[] earliestFirst(final int threads, final long[] work, final long[] offset, final long duration) {
        final Region[] regions = IntStream.range(0, work.length).mapToObj(i -> new Region(i, work[i], offset[i])).toArray(Region[]::new);
        final java.util.PriorityQueue<Region> waiting = new java.util.PriorityQueue<>(java.util.Comparator.comparingLong((Region region) -> region.deadline).thenComparingLong(region -> region.id));
        waiting.addAll(List.of(regions));
        final java.util.PriorityQueue<Map.Entry<Long, Region>> ends = new java.util.PriorityQueue<>(Map.Entry.comparingByKey());
        for (long now = 0L; now < duration; ) {
            while (!ends.isEmpty() && ends.peek().getKey() <= now) {
                final Region done = ends.poll().getValue();
                ++done.ticks;
                done.deadline = Math.max(now, done.deadline + INTERVAL);
                waiting.add(done);
            }
            while (ends.size() < threads && !waiting.isEmpty() && waiting.peek().deadline <= now) {
                final Region next = waiting.poll();
                next.worstLate = Math.max(next.worstLate, now - next.deadline);
                ends.add(Map.entry(now + next.work, next));
            }
            now = Math.min(ends.isEmpty() ? Long.MAX_VALUE : ends.peek().getKey(), ends.size() < threads && !waiting.isEmpty() ? waiting.peek().deadline : Long.MAX_VALUE);
        }
        return regions;
    }

    private static Plan planFor(final int threads, final long[] work) {
        final Map<Long, Double> loads = new HashMap<>();
        for (int i = 0; i < work.length; ++i) {
            loads.put((long)i, (double)work[i] / INTERVAL);
        }
        return new RegionPlacement(Threads.separate(threads)).update(loads);
    }

    @Test
    void 同時錯開時執行緒夠用就不必排隊() {
        final long[] work = new long[24]; // 同一個區域分出來的，全部同時到期；8 條用掉一半
        java.util.Arrays.fill(work, 8_300_000L);
        final Region[] together = simulate(planFor(8, work), work, new long[24], 20_000L * MILLI);
        final Region[] spread = simulate(planFor(8, work), work, new long[24], 20_000L * MILLI, new TickSpacing.Load(0L));
        assertTrue(java.util.stream.Stream.of(together).anyMatch(region -> region.lastLate >= 15L * MILLI));
        for (final Region region : spread) {
            assertTrue(region.lastLate < 5L * MILLI, "區域 " + region.id + " 晚了 " + region.lastLate / 1e6 + " ms");
            assertTrue(region.ticks >= together[(int)region.id].ticks - 1, "挪動最多少一個 tick：" + region.ticks);
        }
    }

    @Test
    void 執行緒不夠用時不挪動只由排隊決定() {
        final long[] work = new long[24];
        java.util.Arrays.fill(work, 0, 12, 60L * MILLI);
        java.util.Arrays.fill(work, 12, 24, MILLI);
        final long duration = 20_000L * MILLI;
        final Region[] alone = simulate(planFor(8, work), work, new long[24], duration);
        final Region[] both = simulate(planFor(8, work), work, new long[24], duration, new TickSpacing.Load(0L));
        for (int i = 0; i < work.length; ++i) {
            assertTrue(both[i].shifted <= INTERVAL, "區域 " + i + " 挪了 " + both[i].shifted / 1e6 + " ms");
            assertTrue(both[i].ticks >= alone[i].ticks * 0.98, "區域 " + i + "：" + alone[i].ticks + " -> " + both[i].ticks);
        }
    }

    @Test
    void 每個區域都會執行而且不比原本慢() {
        double sumRatio = 0.0;
        final long[] worstLightExtra = new long[2];
        final double[] worst = {1.0, 1.0};
        final int[] cases = new int[2];
        final double[][] groups = new double[2][4]; // 每組的輕、重區域，平均 tick 數和原本的比值
        final int runs = 2000;
        for (long seed = 0L; seed < runs; ++seed) {
            final Random random = new Random(seed);
            final int threads = 1 + random.nextInt(random.nextBoolean() ? 4 : 24);
            final int count = 1 + random.nextInt(threads * 4);
            final double heavyShare = random.nextDouble();
            final long[] work = new long[count];
            final long[] offset = new long[count];
            final Map<Long, Double> loads = new HashMap<>();
            for (int i = 0; i < count; ++i) {
                work[i] = random.nextDouble() < heavyShare ? random.nextLong(10L * MILLI, 120L * MILLI) : random.nextLong(MILLI / 10L, 5L * MILLI);
                offset[i] = random.nextLong(INTERVAL);
                loads.put((long)i, (double)work[i] / INTERVAL);
            }
            final RegionPlacement placement = new RegionPlacement(Threads.separate(threads));
            final long duration = 10_000L * MILLI;
            final Plan plan = placement.update(loads);
            final int kind = placement.keepsLastFree() ? 0 : 1;
            final Region[] ours;
            try {
                ours = simulate(plan, work, offset, duration);
            } catch (final AssertionError error) {
                throw new AssertionError("seed " + seed, error);
            }
            final Region[] base = earliestFirst(threads, work, offset, duration);
            int worstOurs = Integer.MAX_VALUE;
            int worstBase = Integer.MAX_VALUE;
            for (int i = 0; i < count; ++i) {
                assertNotEquals(0, ours[i].ticks, "seed " + seed + " 區域 " + i + " 沒有執行過");
                worstOurs = Math.min(worstOurs, ours[i].ticks);
                worstBase = Math.min(worstBase, base[i].ticks);
                if (loads.get((long)i) < RegionPlacement.HEAVY) {
                    worstLightExtra[kind] = Math.max(worstLightExtra[kind], ours[i].worstLate - base[i].worstLate);
                }
            }
            double[] light = {0, 0, 0, 0};
            for (int i = 0; i < count; ++i) {
                final int at = loads.get((long)i) < RegionPlacement.HEAVY ? 0 : 1;
                light[at] += (double)ours[i].ticks / base[i].ticks;
                ++light[2 + at];
            }
            for (int at = 0; at < 2; ++at) {
                if (light[2 + at] > 0) {
                    groups[kind][at] += light[at] / light[2 + at];
                    ++groups[kind][2 + at];
                }
            }
            final double ratio = (double)worstOurs / worstBase;
            assertTrue(ratio > 0.9, "seed " + seed + "：最差區域由 " + worstBase + " 變成 " + worstOurs + " 個 tick");
            ++cases[kind];
            worst[kind] = Math.min(worst[kind], ratio);
            sumRatio += ratio;
        }
        System.out.printf("最差區域的 tick 數，和原本相比平均 %.4f。執行緒夠用 %d 組：最低 %.4f，輕的區域最久等待最多增加 %.1f ms；不夠用 %d 組：最低 %.4f、%.1f ms%n",
            sumRatio / runs, cases[0], worst[0], worstLightExtra[0] / 1e6, cases[1], worst[1], worstLightExtra[1] / 1e6);
        for (final double[] group : groups) {
            System.out.printf("平均 tick 數和原本的比值：輕的 %.4f、重的 %.4f%n", group[0] / group[2], group[1] / group[3]);
        }
    }
}
