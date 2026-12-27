package lightcone.schedule;

import java.util.Arrays;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/** 一步一步模擬每次都由最早到期的區域先執行的排程器，叫醒執行緒需要一點時間。 */
final class RegionSimulation {

    static final long MICRO = 1_000L;
    static final long MILLI = 1_000_000L;
    static final long TICK = 50L * MILLI;

    private static final class Region {
        final LongSupplier work;
        final @Nullable TickSpacing spacing;
        long deadline;
        /** 執行緒醒來的時間，不會早於 {@link #deadline}。 */
        long ready;
        long started;
        long done;
        int ticks;

        Region(final LongSupplier work, final @Nullable TickSpacing spacing) {
            this.work = work;
            this.spacing = spacing;
        }
    }

    private final int threads;
    private final Region[] regions;
    /** 往後挪了幾次。 */
    int shifts;
    /** 同時執行 i 個區域的時間。 */
    final long[] together;

    /** 所有區域一開始的時間都相同。 */
    RegionSimulation(final int threads, final boolean spacing, final LongSupplier... work) {
        this.threads = threads;
        this.together = new long[threads + 1];
        final TickSpacing.Load load = new TickSpacing.Load(0L);
        this.regions = Arrays.stream(work).map(each -> new Region(each, spacing ? new TickSpacing(load) : null)).toArray(Region[]::new);
    }

    /** @param warmup 這之前的不算進統計 */
    void run(final long until, final long warmup, final Random random) {
        final PriorityQueue<Region> waiting = new PriorityQueue<>(Comparator.comparingLong(region -> region.ready));
        final PriorityQueue<Region> running = new PriorityQueue<>(Comparator.comparingLong(region -> region.done));
        for (final Region region : this.regions) {
            region.ready = random.nextLong(60L * MICRO);
            waiting.add(region);
        }
        long last = 0L;
        while (true) {
            final long start = running.size() == this.threads || waiting.isEmpty() ? Long.MAX_VALUE : Math.max(last, waiting.peek().ready);
            final long end = running.isEmpty() ? Long.MAX_VALUE : running.peek().done;
            final long now = Math.min(start, end);
            if (now >= until) {
                return;
            }
            if (now > warmup) {
                this.together[running.size()] += now - Math.max(last, warmup);
            }
            last = now;
            if (end <= start) {
                final Region region = running.remove();
                long next = region.deadline + TICK;
                if (region.spacing != null) {
                    final long shift = region.spacing.end(region.started, now, TICK);
                    if (shift != 0L && now >= warmup) {
                        ++this.shifts;
                    }
                    next += shift;
                }
                region.deadline = Math.max(next, now); // 和伺服器一樣：沒有落後時間隔固定，落後時從現在算起
                region.ready = region.deadline + random.nextLong(60L * MICRO);
                waiting.add(region);
            } else {
                final Region region = waiting.remove();
                region.started = now;
                region.done = now + Math.max(1L, region.work.getAsLong());
                if (now >= warmup) {
                    ++region.ticks;
                }
                running.add(region);
                if (region.spacing != null) {
                    region.spacing.begin();
                }
            }
        }
    }

    int leastTicks() {
        return Arrays.stream(this.regions).mapToInt(region -> region.ticks).min().getAsInt();
    }

    /** 執行期間，平均有幾個別的區域也在執行。 */
    double others() {
        double busy = 0.0;
        double sum = 0.0;
        for (int i = 1; i < this.together.length; ++i) {
            busy += (double)i * this.together[i];
            sum += (double)i * (i - 1) * this.together[i];
        }
        return busy == 0.0 ? 0.0 : sum / busy;
    }

    /** 每個區域平常花的時間在範圍裡，每次再有一半到一倍半的變化。 */
    static LongSupplier[] work(final Random random, final int count, final long least, final long most) {
        return IntStream.range(0, count).mapToObj(_ -> {
            final long usual = least + random.nextLong(most - least);
            return (LongSupplier)() -> usual / 2L + random.nextLong(usual);
        }).toArray(LongSupplier[]::new);
    }
}
