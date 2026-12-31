package lightcone.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/** 模擬用的執行環境：同一份情境可以跑在可重播的排程，或真實多執行緒上。 */
abstract class SimulatedThreads implements ThreadControl {

    /** 情境失敗後讓所有執行緒離開。 */
    static final class Abort extends Error {
        private static final long serialVersionUID = 1L;

        Abort() {
            super(null, null, false, false);
        }
    }

    /** 模擬裡的一把鎖；真實模式輪流用 ReentrantLock 與 synchronized。 */
    static final class SimLock {
        final String name;
        final ReentrantLock real;
        volatile SimThread owner;

        SimLock(String name, boolean monitor) {
            this.name = name;
            this.real = monitor ? null : new ReentrantLock();
        }
    }

    record Entered(long confirmedEra, boolean nested) {}

    static final class SimThread {
        final String name;
        final Random random;
        final Runnable body;
        Thread thread;
        volatile boolean done;
        volatile SimLock waitingFor;

        // 決定性排程用
        final Semaphore turn = new Semaphore(0);
        BooleanSupplier ready;
        long deadline;
        boolean parked;
        boolean permit;

        // 情境用；volatile 的欄位會被其他執行緒拿來核對
        volatile SimulatedWorld.Region unit;
        volatile boolean free;
        /** 標示支援的外掛停下來等的事；null 代表沒有在等。 */
        volatile SimulatedWorld.Request request;
        volatile boolean pastLock;
        volatile int depth;
        /** 核心操作做到一半的 section，包含用獨占在別的區域做的；同一條執行緒的巢狀事件也不可以碰。 */
        final Set<Integer> halfway = ConcurrentHashMap.newKeySet();
        /** 停下來等的時候，核心正在做到一半的其他區域；等完之前它們不會往前走。 */
        final java.util.concurrent.CopyOnWriteArrayList<SimulatedWorld.Region> held = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 等完之後拿不回獨占，但核心還沒做完的區域：到工作單位結束或下一次等待之前，它們照樣不可以往前走。 */
        final java.util.concurrent.CopyOnWriteArrayList<SimulatedWorld.Region> kept = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 要求別的區域的途中失去了獨占；存取過的區域都停到工作單位結束。 */
        boolean lostHalfway;
        /** 目前的區域被別人停著，但那個人卡在自己手上的鎖，只好先往下走；到下一次檢查為止。 */
        volatile boolean pastKeeper;
        /** 其中由這條執行緒標記成執行中的，和 RegionAccess 相同：到工作單位結束才還。 */
        final List<SimulatedWorld.Region> marked = new ArrayList<>();
        SimulatedWorld.Region ticking;
        /** 停在事件呼叫點等權杖，或正要進去、剛出來；這時別人可以存取它的區域。 */
        volatile boolean atEvent;
        /** 和 PluginContext 相同：這段獨占裡已經確認過、不必再問協調器的區域。 */
        long confirmedEra;
        /** 每一層外掛呼叫各一個：進入時的 {@link #confirmedEra}，以及是不是用 enterNested 進入的。 */
        final java.util.ArrayDeque<Entered> entered = new java.util.ArrayDeque<>();
        final Set<SimulatedWorld.Region> confirmed = new java.util.HashSet<>();
        /** 和 {@link #confirmedEra} 相同時，這段獨占裡讀取哪裡都不必再確認。 */
        long readsAll = -1L;
        /** 進入最外層外掛程式碼時的全域次數與鎖循環次數。 */
        long entryMark;
        long lockMark;
        /** 進入最外層外掛程式碼之前，全域發生過幾次和鎖互相卡住。 */
        long stuckMark;
        /** 先取得權杖之後，全域有人因為鎖而前進過幾次。 */
        long keepMark;
        final List<Integer> tickets = new ArrayList<>();

        SimThread(String name, long seed, Runnable body) {
            this.name = name;
            this.random = new Random(mix(seed));
            this.body = body;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    static final ThreadLocal<SimThread> CURRENT = new ThreadLocal<>();

    final List<SimThread> all = new ArrayList<>();
    /** 停住時附上協調器的狀態。 */
    java.util.function.Supplier<String> state = () -> "";
    volatile String failure;
    volatile boolean aborted;

    /** 連號小種子的 Random 第一次抽樣高度相關，先打散。 */
    static long mix(long z) {
        z = (z + 0x9E3779B97F4A7C15L) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    void add(String name, long seed, Runnable body) {
        all.add(new SimThread(name, seed, body));
    }

    /** 任何地方都可能切換執行緒。 */
    abstract void step();

    /** 保護情境裡的分組結構；持有時不可以呼叫 {@link PluginGate}。 */
    abstract void lock();

    abstract void unlock();

    /** 必須持有 {@link #lock}；等待期間放掉。 */
    abstract void await(BooleanSupplier ready);

    /** 不可以持有 {@link #lock}。等到成立或時間用完；{@code nanos} 小於 0 時一直等。 */
    abstract void sleep(BooleanSupplier ready, long nanos);

    abstract void locked(SimLock lock, Runnable body);

    abstract void run();

    /** 有人等得比診斷門檻久。 */
    void stalled(String description) {
        fail("死結：" + description);
    }

    Abort fail(String message) {
        synchronized (this) {
            if (failure == null) {
                failure = message;
            }
        }
        aborted = true;
        throw new Abort();
    }

    void body(SimThread t) {
        CURRENT.set(t);
        t.thread = Thread.currentThread();
        try {
            t.body.run();
        } catch (Abort ignored) {
            // 失敗原因已經記下
        } catch (Throwable e) {
            synchronized (this) {
                if (failure == null) {
                    failure = "例外 " + e + (e.getStackTrace().length > 0 ? " @ " + e.getStackTrace()[0] : "");
                }
            }
            aborted = true;
        }
    }

    /**
     * 一次只讓一條執行緒前進，由種子決定順序。時間是虛擬的，只有所有人都在等時才會跳到最近的期限，
     * 所以漏掉的喚醒會變成多出來的時間跳躍，連續跳躍都沒有人前進就是死結。
     */
    static final class Deterministic extends SimulatedThreads {
        private static final int MAX_JUMPS = 12_000; // 有上限的等待每隔一小段時間看一次，要夠它們等完
        private final Random random;
        private final int switchPercent;
        private long time;
        private int jumps;
        private long steps;
        /** 睡著之後靠期限而不是靠喚醒才醒來的次數。 */
        long lateWakes;

        Deterministic(long seed) {
            random = new Random(mix(seed));
            switchPercent = new int[] {2, 8, 25, 60}[(int) Math.floorMod(seed, 4L)];
        }

        @Override
        void run() {
            CountDownLatch finished = new CountDownLatch(all.size());
            for (SimThread t : all) {
                t.thread = Thread.ofVirtual().unstarted(() -> {
                    t.turn.acquireUninterruptibly();
                    if (!aborted) {
                        body(t);
                    }
                    t.done = true;
                    pass(t);
                    finished.countDown();
                });
            }
            all.forEach(t -> t.thread.start());
            pass(null);
            try {
                finished.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        private void pass(SimThread me) {
            try {
                next(me);
            } catch (Abort ignored) {
                // 失敗原因已經記下
            }
            if (aborted) {
                all.forEach(t -> t.turn.release());
            }
        }

        private void next(SimThread me) {
            if (aborted) {
                throw new Abort();
            }
            if (++steps > 5_000_000) {
                throw fail("步數過多");
            }
            List<SimThread> ready = new ArrayList<>();
            SimThread earliest = null;
            boolean live = false;
            for (SimThread t : all) {
                if (t.done) {
                    continue;
                }
                live = true;
                if (t.ready == null || t.ready.getAsBoolean()) {
                    ready.add(t);
                } else if (t.deadline != 0 && (earliest == null || t.deadline < earliest.deadline)) {
                    earliest = t;
                }
            }
            if (!live) {
                return;
            }
            SimThread chosen;
            if (!ready.isEmpty()) {
                chosen = ready.get(random.nextInt(ready.size()));
            } else {
                if (earliest == null || ++jumps > MAX_JUMPS) {
                    throw fail("死結：" + state.get());
                }
                chosen = earliest;
                time = Math.max(time, chosen.deadline);
                if (chosen.parked) {
                    lateWakes++;
                }
            }
            if (chosen != me) {
                chosen.turn.release();
                if (me != null && !me.done) {
                    me.turn.acquireUninterruptibly();
                }
            }
            if (aborted) {
                throw new Abort();
            }
        }

        private void block(BooleanSupplier ready, long nanos, boolean parked) {
            SimThread me = CURRENT.get();
            me.ready = ready;
            me.deadline = nanos < 0 ? 0 : time + nanos + 1;
            me.parked = parked;
            next(me);
            me.ready = null;
        }

        @Override
        void step() {
            jumps = 0;
            if (aborted) {
                throw new Abort();
            }
            if (random.nextInt(100) < switchPercent) {
                next(CURRENT.get());
            }
        }

        @Override
        void lock() {
        }

        @Override
        void unlock() {
        }

        @Override
        void await(BooleanSupplier ready) {
            this.sleep(ready, -1);
        }

        @Override
        void sleep(BooleanSupplier ready, long nanos) {
            if (!ready.getAsBoolean()) {
                block(ready, nanos, false);
            }
        }

        @Override
        void locked(SimLock lock, Runnable body) {
            SimThread me = CURRENT.get();
            if (lock.owner != null) {
                me.waitingFor = lock;
                block(() -> lock.owner == null, -1, false);
                me.pastLock = true;
                me.waitingFor = null;
            }
            lock.owner = me;
            try {
                body.run();
            } finally {
                lock.owner = null;
            }
        }

        @Override
        public long nanoTime() {
            time += random.nextInt(2000) + (random.nextInt(50) == 0 ? 600_000 : 0);
            return time;
        }

        @Override
        public boolean spin(BooleanSupplier awake, long nanos) {
            if (random.nextBoolean()) {
                block(awake, nanos, false);
            }
            return awake.getAsBoolean();
        }

        @Override
        public void park(long nanos) {
            SimThread me = CURRENT.get();
            block(() -> me.permit, nanos, true);
            me.permit = false;
        }

        @Override
        public void unpark(Thread thread) {
            for (SimThread t : all) {
                if (t.thread == thread) {
                    t.permit = true;
                }
            }
        }

        @Override
        public long lockOwner(long threadId) {
            for (SimThread t : all) {
                if (t.thread.threadId() == threadId) {
                    SimLock lock = t.waitingFor;
                    SimThread owner = lock == null ? null : lock.owner;
                    return owner == null ? NO_OWNER : owner.thread.threadId();
                }
            }
            return NO_OWNER;
        }
    }

    /** 真實多執行緒，隨機加入短暫停頓來打亂時間。 */
    static final class Real extends SimulatedThreads {
        private final ReentrantLock structure = new ReentrantLock();
        private final Condition changed = structure.newCondition();
        private volatile String stall = "";

        /** 電腦太忙時正常的等待也會超過門檻。先記下來，最後真的結束不了才算死結。 */
        @Override
        void stalled(String description) {
            stall = "\n" + description;
        }

        @Override
        void run() {
            for (SimThread t : all) {
                t.thread = new Thread(() -> {
                    try {
                        body(t);
                    } finally {
                        t.done = true;
                        // 失敗離開時可能還拿著，不放掉其他人就結束不了
                        while (structure.isHeldByCurrentThread()) {
                            structure.unlock();
                        }
                    }
                }, t.name);
                t.thread.setDaemon(true);
            }
            all.forEach(t -> t.thread.start());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            for (SimThread t : all) {
                try {
                    t.thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                if (t.thread.isAlive()) {
                    aborted = true;
                    if (failure == null) {
                        failure = "死結：" + t + " 沒有結束" + stall;
                    }
                }
            }
        }

        @Override
        void step() {
            if (aborted) {
                throw new Abort();
            }
            Random random = CURRENT.get().random;
            int dice = random.nextInt(1000);
            if (dice < 60) {
                long end = System.nanoTime() + random.nextInt(8000);
                while (System.nanoTime() < end) {
                    Thread.onSpinWait();
                }
            } else if (dice < 70) {
                Thread.yield();
            } else if (dice < 72) {
                LockSupport.parkNanos(200_000);
            }
        }

        @Override
        void lock() {
            structure.lock();
            if (aborted) {
                throw new Abort();
            }
        }

        @Override
        void unlock() {
            changed.signalAll();
            structure.unlock();
        }

        @Override
        void await(BooleanSupplier ready) {
            while (!ready.getAsBoolean()) {
                if (aborted) {
                    throw new Abort();
                }
                try {
                    changed.await(1, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        @Override
        void sleep(BooleanSupplier ready, long nanos) {
            long start = System.nanoTime();
            while (!ready.getAsBoolean() && (nanos < 0 || System.nanoTime() - start < nanos)) {
                if (aborted) {
                    throw new Abort();
                }
                if (nanos < 0 && System.nanoTime() - start > 20_000_000_000L) {
                    throw fail("死結：" + CURRENT.get() + " 停下來等別人，一直等不到");
                }
                LockSupport.parkNanos(20_000);
            }
        }

        @Override
        void locked(SimLock lock, Runnable body) {
            SimThread me = CURRENT.get();
            me.waitingFor = lock;
            if (lock.real == null) {
                synchronized (lock) {
                    hold(me, lock, body);
                }
            } else {
                lock.real.lock();
                try {
                    hold(me, lock, body);
                } finally {
                    lock.real.unlock();
                }
            }
        }

        private void hold(SimThread me, SimLock lock, Runnable body) {
            me.pastLock = true;
            me.waitingFor = null;
            lock.owner = me;
            try {
                body.run();
            } finally {
                lock.owner = null;
            }
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public boolean spin(BooleanSupplier awake, long nanos) {
            return SYSTEM.spin(awake, nanos);
        }

        @Override
        public void park(long nanos) {
            if (aborted) {
                throw new Abort();
            }
            SYSTEM.park(nanos);
        }

        @Override
        public void unpark(Thread thread) {
            SYSTEM.unpark(thread);
        }

        @Override
        public long lockOwner(long threadId) {
            return SYSTEM.lockOwner(threadId);
        }
    }
}
