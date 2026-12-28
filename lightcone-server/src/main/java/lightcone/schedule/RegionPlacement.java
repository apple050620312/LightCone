package lightcone.schedule;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 依負載決定重的區域優先由哪條執行緒執行。只做計算，不碰執行緒與作業系統。
 *
 * <p>重的區域各自固定在不同的執行緒，由最重的先挑。輕的區域不固定。固定只是優先順序：那條執行緒沒空時立刻交給
 * 其他閒置的執行緒，所以分配得再差也不會有區域沒人執行。排隊的順序見 {@link RunQueue}。
 *
 * <p>重的區域比執行緒少時，最後一條執行緒不讓任何區域固定，輕的區域比較不會占用別人固定的執行緒。
 *
 * <p>同一個物件不可以同時由多條執行緒使用；算出來的 {@link Plan} 不會再改變，可以任意共用。
 */
public final class RegionPlacement {

    /** 沒有固定的執行緒。 */
    public static final int NONE = -1;

    // 以下是起始值，要用實際負載校正
    /** 用掉幾顆核心以上算重；原本就算重的，低於 {@link #STAYS_HEAVY} 才改成輕，避免在門檻附近反覆改變。 */
    static final double HEAVY = 0.25;
    static final double STAYS_HEAVY = 0.15;
    /** 兩個負載互相影響的程度。同一條執行緒必須輪流，所以是 1。 */
    private static final double SAME_CORE = 0.4;
    private static final double SAME_CACHE = 0.02;
    private static final double UNPLACED = 0.5;
    /** 換執行緒要重新填快取。 */
    private static final double MOVE = 0.05;
    private static final double MIN_GAIN = 0.02;
    private static final double MIN_GAIN_SHARE = 0.1;
    /** 連續幾次都比較好才搬。 */
    static final int BETTER_ROUNDS = 3;
    /** 搬過之後隔幾次才能再搬，也是恢復空出最後一條執行緒之前要觀察的次數。 */
    static final int SETTLE_ROUNDS = 10;

    private static final double MAX_LOAD = 16.0;
    /** 輕的區域合計占執行緒的比例：低於前者才讓它們先執行，高於後者就恢復。占得多時，先執行會拖慢稍重一點的區域。 */
    private static final double LIGHT_FIRST = 0.2;
    private static final double LIGHT_LIMIT = 0.3;

    /**
     * 每條執行緒預定使用的實體核心與 L3。不知道時用 {@link #separate}。
     *
     * @param core 值相同代表共用一顆實體核心
     * @param cache 值相同代表共用一組 L3
     */
    public record Threads(List<Integer> core, List<Integer> cache) {

        public Threads {
            if (core.size() != cache.size() || core.isEmpty()) {
                throw new IllegalArgumentException("核心與 L3 的數量不同或沒有執行緒");
            }
            core = List.copyOf(core);
            cache = List.copyOf(cache);
        }

        /** 當作每條執行緒都有自己的核心。 */
        public static Threads separate(final int count) {
            final List<Integer> core = new ArrayList<>();
            for (int i = 0; i < count; ++i) {
                core.add(i);
            }
            return new Threads(core, java.util.Collections.nCopies(count, 0));
        }

        int count() {
            return this.core.size();
        }
    }

    /**
     * 一次計算的結果。沒有列在 {@code heavy} 的區域，包括計算之後才出現的，都當成輕的。
     *
     * @param heavy 重的區域
     * @param homes 重的區域固定在哪條執行緒；放不下的不會出現
     * @param threads 執行緒數
     * @param lightFirst 輕的區域加起來用不到多少，排隊時可以讓它們先執行
     * @param spare 全部的執行緒，由最適合臨時接手別的區域的開始：先用沒有固定區域、也不和重的共用核心的
     */
    public record Plan(Set<Long> heavy, Map<Long, Integer> homes, int threads, boolean lightFirst, List<Integer> spare) {

        public Plan {
            heavy = Set.copyOf(heavy);
            homes = Map.copyOf(homes);
            spare = List.copyOf(spare);
        }

        /** 全部當成輕的。 */
        static Plan none(final int threads) {
            return new Plan(Set.of(), Map.of(), threads, false, spareOrder(Threads.separate(threads), Set.of()));
        }

        public int home(final long region) {
            return this.homes.getOrDefault(region, NONE);
        }
    }

    /** 由後往前，把前面留給固定的區域。 */
    private static List<Integer> spareOrder(final Threads threads, final Set<Integer> homes) {
        final Set<Integer> cores = new HashSet<>();
        homes.forEach(home -> cores.add(threads.core.get(home)));
        final List<Integer> ret = new ArrayList<>();
        for (int thread = threads.count() - 1; thread >= 0; --thread) {
            ret.add(thread);
        }
        ret.sort(Comparator.comparingInt(thread -> homes.contains(thread) ? 2 : cores.contains(threads.core.get(thread)) ? 1 : 0));
        return ret;
    }

    private static final class Placed {
        int home = NONE;
        long movedRound;
    }

    private record Region(long id, double load) {}

    private static final Comparator<Region> HEAVIEST_FIRST =
        Comparator.comparingDouble(Region::load).reversed().thenComparingLong(Region::id);

    private final Threads threads;
    private final Map<Long, Placed> placed = new HashMap<>();
    private long round;
    private boolean reserved = true;
    private boolean lightFirst;
    private int fittingRounds;
    private int betterRounds;

    public RegionPlacement(final Threads threads) {
        this.threads = threads;
    }

    /**
     * 固定的間隔呼叫一次，大約一秒。
     *
     * @param loads 每個區域需要幾顆核心，見 {@link lightcone.cpu.RegionLoad#cores}。沒有列出的區域視為已經消失
     */
    public Plan update(final Map<Long, Double> loads) {
        ++this.round;
        final int count = this.threads.count();
        final List<Region> heavy = new ArrayList<>();
        loads.forEach((id, value) -> {
            final double load = Math.min(value, MAX_LOAD); // NaN 比較的結果是 false，會當成輕的
            if (count > 1 && load >= (this.placed.containsKey(id) ? STAYS_HEAVY : HEAVY)) {
                heavy.add(new Region(id, load));
            }
        });
        double light = 0.0;
        for (final double value : loads.values()) {
            light += value > 0.0 ? Math.min(value, MAX_LOAD) : 0.0;
        }
        for (final Region region : heavy) {
            light -= region.load;
        }
        this.lightFirst = light <= count * (this.lightFirst ? LIGHT_LIMIT : LIGHT_FIRST);

        heavy.sort(HEAVIEST_FIRST);
        final Map<Long, Double> heavyLoads = new HashMap<>();
        heavy.forEach(region -> heavyLoads.put(region.id, region.load));
        this.placed.keySet().retainAll(heavyLoads.keySet());

        final int usable = this.usableThreads(heavy.size());
        final Map<Long, Integer> stay = new HashMap<>();
        final Map<Long, Integer> settling = new HashMap<>();
        this.placed.forEach((id, region) -> {
            if (region.home != NONE && region.home < usable) {
                stay.put(id, region.home);
                if (this.round - region.movedRound < SETTLE_ROUNDS) {
                    settling.put(id, region.home);
                }
            }
        });

        Map<Long, Integer> next = this.assign(heavy, stay, stay, usable);
        final Map<Long, Integer> fresh = this.assign(heavy, settling, stay, usable);
        final double before = this.conflict(heavy, next);
        if (before - this.conflict(heavy, fresh) > Math.max(MIN_GAIN, before * MIN_GAIN_SHARE)) {
            if (++this.betterRounds >= BETTER_ROUNDS) {
                this.betterRounds = 0;
                next = fresh;
            }
        } else {
            this.betterRounds = 0;
        }

        for (final Region region : heavy) {
            final Placed state = this.placed.computeIfAbsent(region.id, id -> new Placed());
            final int home = next.getOrDefault(region.id, NONE);
            if (home != state.home) {
                state.home = home;
                state.movedRound = this.round;
            }
        }
        return new Plan(heavyLoads.keySet(), next, count, this.lightFirst, spareOrder(this.threads, new HashSet<>(next.values())));
    }

    /** 目前是不是空出最後一條執行緒，不讓區域固定在那裡。 */
    boolean keepsLastFree() {
        return this.threads.count() > 1 && this.reserved;
    }

    /** 重的區域可以固定在前面幾條執行緒。 */
    private int usableThreads(final int heavy) {
        final int count = this.threads.count();
        if (heavy > count - 1) {
            this.reserved = false;
            this.fittingRounds = 0;
        } else if (!this.reserved && ++this.fittingRounds >= SETTLE_ROUNDS) {
            this.reserved = true;
        }
        return this.reserved ? count - 1 : count;
    }

    /**
     * 由最重的開始，各自挑影響最小的執行緒。
     *
     * @param fixed 不可以改變的
     * @param current 目前的位置，其他條件差不多時留在原地
     */
    private Map<Long, Integer> assign(final List<Region> heavy, final Map<Long, Integer> fixed, final Map<Long, Integer> current, final int usable) {
        final double[] load = new double[this.threads.count()];
        final Map<Long, Integer> ret = new HashMap<>(fixed);
        for (final Region region : heavy) {
            final Integer home = fixed.get(region.id);
            if (home != null) {
                load[home] += region.load;
            }
        }
        for (final Region region : heavy) {
            if (fixed.containsKey(region.id)) {
                continue;
            }
            final int now = current.getOrDefault(region.id, NONE);
            int best = NONE;
            double lowest = Double.POSITIVE_INFINITY;
            for (int thread = 0; thread < usable; ++thread) {
                if (load[thread] > 0.0 && load[thread] + region.load > 1.0) {
                    continue; // 固定在一起反而追不上，不如讓有空的執行緒去做
                }
                final double cost = this.pressure(load, thread) + (thread == now ? 0.0 : MOVE);
                if (cost < lowest) {
                    lowest = cost;
                    best = thread;
                }
            }
            if (best != NONE) {
                load[best] += region.load;
                ret.put(region.id, best);
            }
        }
        return ret;
    }

    /** 放在這條執行緒上會受到多少影響。 */
    private double pressure(final double[] load, final int thread) {
        double ret = load[thread];
        for (int other = 0; other < load.length; ++other) {
            if (other != thread) {
                ret += load[other] * this.influence(thread, other);
            }
        }
        return ret;
    }

    private double influence(final int first, final int second) {
        return this.threads.core.get(first).equals(this.threads.core.get(second)) ? SAME_CORE
            : this.threads.cache.get(first).equals(this.threads.cache.get(second)) ? SAME_CACHE : 0.0;
    }

    /** 所有區域互相影響的總和；每個都單獨在一顆核心時接近 0。 */
    private double conflict(final List<Region> heavy, final Map<Long, Integer> homes) {
        double ret = 0.0;
        for (int i = 0; i < heavy.size(); ++i) {
            final Region region = heavy.get(i);
            final int home = homes.getOrDefault(region.id, NONE);
            if (home == NONE) {
                ret += region.load * UNPLACED;
                continue;
            }
            for (int j = 0; j < i; ++j) {
                final int other = homes.getOrDefault(heavy.get(j).id, NONE);
                if (other != NONE) {
                    ret += region.load * heavy.get(j).load * (home == other ? 1.0 : this.influence(home, other));
                }
            }
        }
        return ret;
    }
}
