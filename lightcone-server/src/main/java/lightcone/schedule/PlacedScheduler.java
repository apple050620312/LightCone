package lightcone.schedule;

import ca.spottedleaf.concurrentutil.scheduler.SchedulableTick;
import ca.spottedleaf.concurrentutil.scheduler.Scheduler;
import io.papermc.paper.threadedregions.TickRegionScheduler.RegionScheduleHandle;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import lightcone.schedule.RegionPlacement.Plan;
import lightcone.schedule.RegionPlacement.Threads;

/**
 * 最早到期的區域先執行，並讓重的區域固定在不同的執行緒。規則見 {@link RegionPlacement} 與 {@link RunQueue}。
 *
 * <p>設定關閉時用的是原本的排程器。兩者都只安排 tick；tick 之間的工作由 {@link EarlyChunkTasks} 用自己的執行緒處理，
 * 同一個區域的 tick 會等它做完手上那一件。
 *
 * <p>{@link TickSpacing} 可以同時開啟。執行緒還有餘裕時由它把開始的時間錯開，這裡只決定由哪一條執行；平均用到約八成以上時它不再挪動，
 * 同時到期的太多就由這裡決定先後。挪動只是換一個預定的時間，不會被當成落後；分配執行緒只看負載，也不受影響。
 */
public final class PlacedScheduler extends Scheduler {

    private static final long PLAN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1L);

    /** 從工作讀取需要的資料。 */
    interface Regions {

        /** 預定開始的時間，和 {@link System#nanoTime} 同一個基準。 */
        long start(SchedulableTick task);

        long id(SchedulableTick task);

        /** 真的開始一個 tick 時才會改變的值。 */
        long lastTick(SchedulableTick task);

        /** 需要幾顆核心；不算區域或已經取消時是 {@link Double#NaN}。 */
        double load(SchedulableTick task);
    }

    private static final Regions SERVER = new Regions() {
        @Override
        public long start(final SchedulableTick task) {
            return ((RegionScheduleHandle)task).lightcone$scheduledStart();
        }

        @Override
        public long lastTick(final SchedulableTick task) {
            return ((RegionScheduleHandle)task).lightcone$lastTickStart();
        }

        @Override
        public long id(final SchedulableTick task) {
            final RegionScheduleHandle handle = (RegionScheduleHandle)task;
            return handle.region == null ? RunQueue.GLOBAL : handle.region.region.id;
        }

        @Override
        public double load(final SchedulableTick task) {
            final RegionScheduleHandle handle = (RegionScheduleHandle)task;
            return handle.region == null || handle.region.lightcone$load == null || handle.isMarkedAsNonSchedulable() ? Double.NaN : handle.region.lightcone$load.cores();
        }
    };

    private final Regions regions;
    private final Object lock = new Object();
    private final RunQueue<SchedulableTick> queue;
    private final Map<SchedulableTick, RunQueue.Entry<SchedulableTick>> entries = new IdentityHashMap<>();
    private final Thread[] threads;
    /** 時間都減去它，比較大小時就不必擔心 {@link System#nanoTime} 溢位。 */
    private final long epoch = System.nanoTime();
    private long nextPlan = PLAN_INTERVAL_NANOS;
    private volatile Plan plan;
    private volatile boolean halted;

    /** 只能由取得這次重新分配工作的執行緒使用，見 {@link #replan}。 */
    private final RegionPlacement placement;
    private final Object placementLock = new Object();

    public PlacedScheduler(final Threads layout, final ThreadFactory factory) {
        this(layout, factory, SERVER);
    }

    PlacedScheduler(final Threads layout, final ThreadFactory factory, final Regions regions) {
        this.regions = regions;
        final int count = layout.count();
        this.queue = new RunQueue<>(count);
        this.placement = new RegionPlacement(layout);
        this.plan = Plan.none(count);
        this.threads = new Thread[count];
        for (int i = 0; i < count; ++i) {
            final int thread = i;
            this.threads[i] = factory.newThread(() -> this.work(thread));
        }
    }

    public void start() {
        for (final Thread thread : this.threads) {
            thread.start();
        }
    }

    /** 目前的分配，給狀態指令顯示。 */
    public Plan plan() {
        return this.plan;
    }

    private long now() {
        return System.nanoTime() - this.epoch;
    }

    private void work(final int self) {
        final BitSet wakes = new BitSet();
        RunQueue.Entry<SchedulableTick> done = null;
        boolean again = false;
        boolean ticked = false;
        while (!this.halted) {
            RunQueue.Entry<SchedulableTick> next = null;
            List<SchedulableTick> snapshot = null;
            long sleepUntil = 0L;
            // 結束上一個和取下一個在同一次上鎖裡完成，區域很多時才不會都卡在這裡
            synchronized (this.lock) {
                final long now = this.now();
                if (done != null) {
                    // 執行期間可能被取消，取消之後也可能又重新排定
                    final boolean known = this.entries.get(done.task) == done;
                    if (known && !again) {
                        this.entries.remove(done.task);
                    }
                    if (!ticked) {
                        this.queue.yielded(done);
                    }
                    this.queue.finish(self, known && again ? done : null, known && again ? this.deadline(done.task) : 0L, now);
                    done = null;
                }
                if (now >= this.nextPlan) {
                    this.nextPlan = now + PLAN_INTERVAL_NANOS;
                    snapshot = List.copyOf(this.entries.keySet());
                } else {
                    next = this.take(self, now);
                    if (next == null) {
                        sleepUntil = this.queue.sleep(self);
                    }
                }
                this.queue.drainWakes(self, wakes);
            }
            this.wake(wakes);
            if (snapshot != null) {
                this.replan(self, snapshot, wakes);
                continue;
            }
            // 上一個區域可能留下中斷旗標，不可以影響下一個
            Thread.interrupted();
            if (next != null) {
                if (this.halted) {
                    return;
                }
                final long last = this.regions.lastTick(next.task);
                again = next.task.runTick();
                ticked = this.regions.lastTick(next.task) != last;
                done = next;
            } else if (sleepUntil == RunQueue.NEVER) {
                LockSupport.park(this);
            } else {
                final long nanos = sleepUntil - this.now();
                if (nanos > 0L) {
                    LockSupport.parkNanos(this, nanos);
                }
            }
        }
    }

    /** 取出現在該執行的區域；還沒有時是 {@code null}。 */
    private RunQueue.Entry<SchedulableTick> take(final int self, final long now) {
        while (true) {
            final RunQueue.Entry<SchedulableTick> entry = this.queue.due(self, now);
            if (entry == null) {
                return null;
            }
            // 排隊期間可能因為區域合併而延後
            final long deadline = this.deadline(entry.task);
            if (deadline <= now || deadline <= entry.deadline()) {
                this.queue.start(self, entry, now);
                return entry;
            }
            this.queue.postpone(entry, deadline, now);
        }
    }

    /** 由剛做完一個區域的執行緒順便計算，不需要另外一條執行緒。 */
    private void replan(final int self, final List<SchedulableTick> tasks, final BitSet wakes) {
        final Map<Long, Double> loads = new HashMap<>();
        for (final SchedulableTick task : tasks) {
            final double load = this.regions.load(task);
            if (!Double.isNaN(load)) {
                loads.put(this.regions.id(task), load);
            }
        }
        synchronized (this.placementLock) {
            final Plan next = this.placement.update(loads);
            synchronized (this.lock) {
                this.plan = next;
                this.queue.setPlan(next, this.now());
                this.queue.drainWakes(self, wakes);
            }
        }
        this.wake(wakes);
    }

    private void wake(final BitSet wakes) {
        for (int thread = wakes.nextSetBit(0); thread >= 0; thread = wakes.nextSetBit(thread + 1)) {
            LockSupport.unpark(this.threads[thread]);
        }
    }

    private long deadline(final SchedulableTick task) {
        return this.regions.start(task) - this.epoch;
    }

    @Override
    public void schedule(final SchedulableTick task) {
        final BitSet wakes = new BitSet();
        synchronized (this.lock) {
            if (this.entries.containsKey(task)) {
                throw new IllegalStateException("已經排定：" + task);
            }
            this.entries.put(task, this.queue.add(task, this.regions.id(task), this.deadline(task), this.now()));
            this.queue.drainWakes(RegionPlacement.NONE, wakes);
        }
        this.wake(wakes);
    }

    @Override
    public boolean cancel(final SchedulableTick task) {
        final BitSet wakes = new BitSet();
        synchronized (this.lock) {
            // 正在執行的也要忘記，結束後才不會再排
            final RunQueue.Entry<SchedulableTick> entry = this.entries.remove(task);
            if (entry == null || !this.queue.remove(entry, this.now())) {
                return false;
            }
            this.queue.drainWakes(RegionPlacement.NONE, wakes);
        }
        this.wake(wakes);
        return true;
    }

    @Override
    public void notifyTasks(final SchedulableTick task) {
        // 和原本的排程器一樣，不提早執行；需要時由 EarlyChunkTasks 處理
    }

    @Override
    public void halt() {
        this.halted = true;
        for (final Thread thread : this.threads) {
            LockSupport.unpark(thread);
        }
    }

    @Override
    public boolean join(final long millis) {
        boolean interrupted = false;
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        try {
            while (true) {
                try {
                    return this.joinInterruptable(millis == 0L ? 0L : Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                } catch (final InterruptedException ex) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** @param millis 0 代表一直等 */
    @Override
    public boolean joinInterruptable(final long millis) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (final Thread thread : this.threads) {
            if (millis == 0L) {
                thread.join();
            } else {
                TimeUnit.NANOSECONDS.timedJoin(thread, Math.max(1L, deadline - System.nanoTime()));
                if (thread.isAlive()) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    public Thread[] getAliveThreads() {
        return Stream.of(this.threads).filter(Thread::isAlive).toArray(Thread[]::new);
    }

    @Override
    public Thread[] getCoreThreads() {
        return this.threads.clone();
    }
}
