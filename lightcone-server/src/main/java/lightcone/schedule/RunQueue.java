package lightcone.schedule;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import lightcone.schedule.RegionPlacement.Plan;

/**
 * 決定每條閒置的執行緒接下來執行哪個區域。只做計算：時間由呼叫者提供，呼叫者要自己上鎖。
 *
 * <p>閒置的執行緒各自等一個最早到期的區域，所以有執行緒閒置時，到期的區域一定馬上有執行緒會執行，不分輕重。
 * 重的區域優先交給固定的執行緒；那條沒空就直接交給別條，不多等。
 *
 * <p>到期的區域比閒置的執行緒多時才需要排隊。原本的排程由到期的時間排，但區域落後之後，到期的時間是由做完的時間算起，
 * 做得越久的區域每次都排得越後面，最慢的會更慢。這裡改由上次開始的時間排，最多提前 {@link #ADVANCE_NANOS}，
 * 否則每次都很久的區域會一直占著執行緒。輕的區域加起來也用不到多少時，再讓它們提前 {@link #LIGHT_NANOS}。
 *
 * <p>全域區域只有一個，晚了會拖慢所有世界的時間與外掛的工作。平常用不到多少時間，由它先執行，見 {@link #GLOBAL_SHARE}。
 *
 * <p>區域的數量只影響排序集合的深度；每次操作另外最多走訪一次閒置的執行緒。
 *
 * @param <T> 要執行的工作
 */
final class RunQueue<T> {

    /** 排隊時最多比到期的時間提前多久。 */
    static final long ADVANCE_NANOS = 75_000_000L;
    /** 輕的區域再提前多久，見 {@link Plan#lightFirst}。 */
    static final long LIGHT_NANOS = 45_000_000L;
    /** 全域區域，見 {@link Entry#region}。 */
    static final long GLOBAL = -1L;
    /** 全域區域用不到自己間隔的幾分之一時才先執行。更久會擠掉別人；衝刺時一做完就到期，也照一般的順序排。 */
    private static final long GLOBAL_SHARE = 4L;
    /** 先執行時提前多久。已經等得更久的區域仍然排在它前面。 */
    private static final long FIRST_NANOS = 1_000_000_000L;
    /** 還沒執行過的區域，當作上一次在這麼久以前開始。 */
    private static final long TICK_NANOS = 50_000_000L;
    /** 到期後這麼久還沒開始，代表等它的執行緒遲遲沒有醒來，任何執行緒都可以接手。 */
    static final long TAKE_OVER_NANOS = 200_000L;
    /** 沒有要等的區域，睡到有人叫醒。 */
    static final long NEVER = Long.MAX_VALUE;

    static final class Entry<T> {
        final T task;
        final long region;
        private final long order;
        private long deadline;
        private long lastStart;
        private long previousStart;
        /** 上一個 tick 用了多久。 */
        private long spent;
        /** 這次輪到時真的開始了 tick。 */
        private boolean ticked;
        /** 排隊的先後。在集合裡的時候不可以改變。 */
        private long rank;
        /** 目前在哪個集合；正在執行或已經結束時是 {@code null}。 */
        private TreeSet<Entry<T>> in;
        /** 正在等它的閒置執行緒。 */
        private int claim = RegionPlacement.NONE;
        /** 上次等它的執行緒，再分配時盡量不換，少叫醒一次。 */
        private int runner = RegionPlacement.NONE;

        private Entry(final T task, final long region, final long order, final long deadline) {
            this.task = task;
            this.region = region;
            this.order = order;
            this.deadline = deadline;
            this.lastStart = deadline - TICK_NANOS;
        }

        long deadline() {
            return this.deadline;
        }
    }

    private final TreeSet<Entry<T>> future = new TreeSet<>((a, b) ->
        a.deadline != b.deadline ? Long.compare(a.deadline, b.deadline) : Long.compare(a.order, b.order));
    private final TreeSet<Entry<T>> ready = new TreeSet<>((a, b) ->
        a.rank != b.rank ? Long.compare(a.rank, b.rank) : Long.compare(a.order, b.order));
    /** 每條閒置的執行緒在等哪個區域。 */
    private final List<Entry<T>> claims;
    /** 每條執行緒目前打算睡到什麼時候；正在執行區域時沒有意義。 */
    private final long[] sleepingUntil;
    private final BitSet idle = new BitSet();
    private final BitSet free = new BitSet();
    private final BitSet homes = new BitSet();
    private Plan plan;
    private long nextOrder;

    RunQueue(final int threads) {
        this.claims = new ArrayList<>(Collections.nCopies(threads, null));
        this.sleepingUntil = new long[threads];
        java.util.Arrays.fill(this.sleepingUntil, NEVER);
        this.idle.set(0, threads);
        this.plan = Plan.none(threads);
    }

    Entry<T> add(final T task, final long region, final long deadline, final long now) {
        final Entry<T> entry = new Entry<>(task, region, this.nextOrder++, deadline);
        this.insert(entry, now);
        this.match(now);
        return entry;
    }

    /** @return 是否還在等待；正在執行或已經結束時是 {@code false} */
    boolean remove(final Entry<T> entry, final long now) {
        if (entry.in == null) {
            return false;
        }
        this.extract(entry);
        this.match(now);
        return true;
    }

    void postpone(final Entry<T> entry, final long deadline, final long now) {
        if (entry.in != null) {
            this.extract(entry);
            entry.deadline = deadline;
            this.insert(entry, now);
            this.match(now);
        }
    }

    /** 已經在排隊的區域到下一次執行才換成新的順序。 */
    void setPlan(final Plan plan, final long now) {
        this.plan = plan;
        this.homes.clear();
        plan.homes().values().forEach(this.homes::set);
        this.match(now);
    }

    /** 這條閒置的執行緒現在該執行的；沒有時是 {@code null}，要睡到 {@link #sleep} 回傳的時間。 */
    Entry<T> due(final int thread, final long now) {
        this.promote(now);
        for (final Entry<T> entry : this.ready) { // 跳過的都有另一條閒置的執行緒在等
            if (entry.claim == RegionPlacement.NONE || entry.claim == thread || now - entry.deadline >= TAKE_OVER_NANOS) {
                return entry;
            }
        }
        return null;
    }

    /** 開始執行 {@link #due} 回傳的工作。 */
    void start(final int thread, final Entry<T> entry, final long now) {
        final boolean expected = entry.claim == thread;
        this.release(thread);
        this.extract(entry);
        entry.previousStart = entry.lastStart;
        entry.lastStart = now;
        entry.ticked = true;
        entry.runner = thread;
        this.idle.clear(thread);
        if (!expected) {
            this.match(now);
        }
    }

    /** 輪到了卻沒有開始 tick，例如全域區域讓其他區域先執行。這次不算，下次才不會排到更後面。要在 {@link #finish} 之前呼叫。 */
    void yielded(final Entry<T> entry) {
        entry.lastStart = entry.previousStart;
        entry.ticked = false;
    }

    /** @param entry 要再次執行的工作，不再執行時是 {@code null} */
    void finish(final int thread, final Entry<T> entry, final long deadline, final long now) {
        this.idle.set(thread);
        this.sleepingUntil[thread] = NEVER;
        if (entry != null) {
            if (entry.ticked) {
                entry.spent = now - entry.lastStart;
            }
            entry.deadline = deadline;
            this.insert(entry, now);
        }
        this.match(now);
    }

    /** 記下這條執行緒準備睡到什麼時候並回傳。 */
    long sleep(final int thread) {
        return this.sleepingUntil[thread] = this.startAt(thread);
    }

    /** 取出需要提早醒來的執行緒。延後的不必叫，時間到了會自己重新檢查。 */
    void drainWakes(final int self, final BitSet into) {
        into.clear();
        for (int thread = this.idle.nextSetBit(0); thread >= 0; thread = this.idle.nextSetBit(thread + 1)) {
            final long start = this.startAt(thread);
            if (thread != self && start < this.sleepingUntil[thread]) {
                this.sleepingUntil[thread] = start;
                into.set(thread);
            }
        }
    }

    private long startAt(final int thread) {
        final Entry<T> entry = this.claims.get(thread);
        return entry == null ? NEVER : entry.deadline;
    }

    private void insert(final Entry<T> entry, final long now) {
        entry.rank = this.rank(entry);
        entry.in = entry.deadline <= now ? this.ready : this.future;
        entry.in.add(entry);
    }

    private long rank(final Entry<T> entry) {
        if (entry.region == GLOBAL && entry.spent * GLOBAL_SHARE < entry.deadline - entry.lastStart) {
            return entry.deadline - FIRST_NANOS;
        }
        final boolean light = this.plan.lightFirst() && !this.plan.heavy().contains(entry.region);
        return Math.max(entry.lastStart, entry.deadline - ADVANCE_NANOS) - (light ? LIGHT_NANOS : 0L);
    }

    private void extract(final Entry<T> entry) {
        entry.in.remove(entry);
        entry.in = null;
        if (entry.claim != RegionPlacement.NONE) {
            this.release(entry.claim);
        }
    }

    private void release(final int thread) {
        final Entry<T> entry = this.claims.set(thread, null);
        if (entry != null) {
            entry.claim = RegionPlacement.NONE;
        }
    }

    private void promote(final long now) {
        while (!this.future.isEmpty() && this.future.first().deadline <= now) {
            final Entry<T> entry = this.future.pollFirst();
            entry.in = this.ready;
            this.ready.add(entry);
        }
    }

    /** 重新決定每條閒置的執行緒等哪個區域。 */
    private void match(final long now) {
        if (this.idle.isEmpty()) {
            return; // 有執行緒空出來時會重新分配
        }
        for (int thread = this.idle.nextSetBit(0); thread >= 0; thread = this.idle.nextSetBit(thread + 1)) {
            this.release(thread);
        }
        this.free.clear();
        this.free.or(this.idle);
        this.promote(now);
        this.claimFrom(this.ready);
        this.claimFrom(this.future);
    }

    private void claimFrom(final TreeSet<Entry<T>> entries) {
        if (this.free.isEmpty() || entries.isEmpty()) {
            return;
        }
        for (final Entry<T> entry : entries) {
            final int thread = this.pick(entry);
            this.free.clear(thread);
            this.claims.set(thread, entry);
            entry.claim = thread;
            entry.runner = thread;
            if (this.free.isEmpty()) {
                return;
            }
        }
    }

    /** 一定要有還沒分配的執行緒。 */
    private int pick(final Entry<T> entry) {
        final int home = this.plan.home(entry.region);
        if (home != RegionPlacement.NONE && this.free.get(home)) {
            return home;
        }
        final boolean stay = entry.runner != RegionPlacement.NONE && this.free.get(entry.runner);
        if (stay && !this.homes.get(entry.runner)) {
            return entry.runner;
        }
        for (final int thread : this.plan.spare()) {
            if (this.free.get(thread)) {
                return stay && this.homes.get(thread) ? entry.runner : thread;
            }
        }
        throw new IllegalStateException("沒有閒置的執行緒");
    }
}
