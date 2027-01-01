package lightcone.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.concurrentutil.scheduler.SchedulableTick;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import lightcone.schedule.RegionPlacement.Threads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 用真的執行緒執行。時間寬鬆，因為測試的電腦可能很忙。 */
@Timeout(60)
final class PlacedSchedulerTest {

    private static final long MILLI = 1_000_000L;

    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private PlacedScheduler scheduler;

    private final class Task extends SchedulableTick {
        final long region;
        final double load;
        final AtomicInteger ticks = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean();
        final Map<String, Integer> threads = new HashMap<>();
        volatile int limit = Integer.MAX_VALUE;
        volatile long interval = 2L * MILLI;
        volatile Runnable during = () -> {};
        /** 這一次比預定晚多久才開始。 */
        volatile long late;
        /** 輪到了卻讓別人先走，沒有真的執行。 */
        volatile BooleanSupplier skips = () -> false;

        Task(final long region, final double load, final long start) {
            this.region = region;
            this.load = load;
            this.setScheduledStart(start);
        }

        long start() {
            return this.getScheduledStart();
        }

        void postpone(final long start) {
            this.setScheduledStart(start);
        }

        @Override
        public boolean runTick() {
            if (!this.running.compareAndSet(false, true)) {
                PlacedSchedulerTest.this.failure.set(new AssertionError("同時執行兩次"));
            }
            this.late = System.nanoTime() - this.start();
            if (this.late < 0L) {
                PlacedSchedulerTest.this.failure.set(new AssertionError("太早執行"));
            }
            if (this.skips.getAsBoolean()) {
                this.setScheduledStart(System.nanoTime());
                this.running.set(false);
                return true;
            }
            this.threads.merge(Thread.currentThread().getName(), 1, Integer::sum);
            if (this.load > 0.25) {
                LockSupport.parkNanos(MILLI / 2L);
            }
            this.during.run();
            this.setScheduledStart(System.nanoTime() + this.interval);
            final boolean again = this.ticks.incrementAndGet() < this.limit;
            this.running.set(false);
            return again;
        }

        @Override
        public boolean hasTasks() {
            return false;
        }

        @Override
        public boolean runTasks(final BooleanSupplier canContinue) {
            return true;
        }
    }

    private PlacedScheduler start(final int threads) {
        final AtomicInteger id = new AtomicInteger();
        this.scheduler = new PlacedScheduler(Threads.separate(threads), run -> {
            final Thread thread = new Thread(run, "t" + id.getAndIncrement());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((which, ex) -> this.failure.set(ex));
            return thread;
        }, new PlacedScheduler.Regions() {
            @Override
            public long start(final SchedulableTick task) {
                return ((Task)task).start();
            }

            @Override
            public long lastTick(final SchedulableTick task) {
                return ((Task)task).ticks.get();
            }

            @Override
            public long id(final SchedulableTick task) {
                return ((Task)task).region;
            }

            @Override
            public double load(final SchedulableTick task) {
                return ((Task)task).load;
            }
        });
        this.scheduler.start();
        return this.scheduler;
    }

    private void await(final BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            if (this.failure.get() != null) {
                throw new AssertionError(this.failure.get());
            }
            Thread.sleep(1L);
        }
    }

    @AfterEach
    void stop() {
        if (this.scheduler != null) {
            this.scheduler.halt();
            assertTrue(this.scheduler.join(20_000L));
            assertEquals(0, this.scheduler.getAliveThreads().length);
        }
        if (this.failure.get() != null) {
            throw new AssertionError(this.failure.get());
        }
    }

    @Test
    void 不斷加入取消與結束也不會漏掉() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(4);
        final ThreadLocalRandom random = ThreadLocalRandom.current();
        final List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 300; ++i) {
            final Task task = new Task(i, random.nextInt(20) == 0 ? 0.6 : 0.01, System.nanoTime() + random.nextLong(5L * MILLI));
            task.limit = 1 + random.nextInt(30);
            tasks.add(task);
            scheduler.schedule(task);
            if (random.nextInt(10) == 0) {
                final Task cancelled = tasks.remove(random.nextInt(tasks.size()));
                scheduler.cancel(cancelled);
                assertFalse(scheduler.cancel(cancelled));
            }
            if (random.nextInt(4) == 0) {
                Thread.sleep(1L);
            }
        }
        this.await(() -> tasks.stream().allMatch(task -> task.ticks.get() == task.limit));
    }

    /**
     * 重的區域一做完就到期，不靠計時器叫醒執行緒。計時器可能晚一毫秒以上（Windows 上很常見），超過
     * {@link RunQueue#TAKE_OVER_NANOS} 之後本來就由任何一條接手，量到的會是電腦的計時，不是固定的規則。
     *
     * <p>電腦很忙時執行緒仍可能被打斷而晚開始，所以只計算還沒到可以接手的時間就開始的。
     */
    @Test
    void 重的區域大多在同一條執行緒() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(4);
        final List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 20; ++i) {
            final Task task = new Task(i, i < 2 ? 0.6 : 0.01, System.nanoTime());
            task.interval = i < 2 ? 0L : 50L * MILLI;
            tasks.add(task);
            scheduler.schedule(task);
        }
        this.await(() -> scheduler.plan().homes().size() == 2);
        assertNotEquals(scheduler.plan().home(0L), scheduler.plan().home(1L));
        final List<Map<String, Integer>> seen = List.of(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        final List<AtomicInteger> counts = List.of(new AtomicInteger(), new AtomicInteger());
        for (int i = 0; i < 2; ++i) { // 固定之前的不算
            final Map<String, Integer> threads = seen.get(i);
            final AtomicInteger count = counts.get(i);
            final Task task = tasks.get(i);
            task.during = () -> {
                if (task.late >= RunQueue.TAKE_OVER_NANOS) {
                    return;
                }
                threads.merge(Thread.currentThread().getName(), 1, Integer::sum);
                count.incrementAndGet();
            };
        }
        this.await(() -> counts.stream().allMatch(count -> count.get() >= 200));
        scheduler.halt();
        assertTrue(scheduler.join(20_000L));
        for (int i = 0; i < 2; ++i) {
            final String home = "t" + scheduler.plan().home(i);
            assertTrue(seen.get(i).getOrDefault(home, 0) * 4 >= counts.get(i).get() * 3, "區域 " + i + " 固定在 " + home + "，實際 " + seen.get(i));
        }
    }

    @Test
    void 等待期間延後的區域不會提早執行() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(2);
        final Task task = new Task(0L, 0.01, System.nanoTime() + 30L * MILLI);
        task.limit = 1;
        scheduler.schedule(task);
        task.postpone(System.nanoTime() + 120L * MILLI);
        this.await(() -> task.ticks.get() == 1);
    }

    @Test
    void 執行期間取消就不再執行() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(2);
        final Task task = new Task(0L, 0.01, System.nanoTime());
        task.during = () -> assertFalse(scheduler.cancel(task), "正在執行的無法阻止");
        scheduler.schedule(task);
        this.await(() -> task.ticks.get() == 1);
        Thread.sleep(30L);
        assertEquals(1, task.ticks.get());
    }

    @Test
    void 輪到了卻讓別人先走時下次照原本的順序() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(1);
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final Task first = new Task(1L, 0.01, System.nanoTime());
        final Task second = new Task(2L, 0.01, System.nanoTime());
        final AtomicBoolean skip = new AtomicBoolean();
        first.skips = () -> {
            skip.set(!skip.get());
            order.add(skip.get() ? "讓" : "一");
            return skip.get();
        };
        second.skips = () -> {
            order.add("二");
            return false;
        };
        first.during = second.during = () -> LockSupport.parkNanos(MILLI);
        first.interval = second.interval = 0L; // 一直都有兩個在等
        scheduler.schedule(first);
        scheduler.schedule(second);
        this.await(() -> order.size() >= 300);
        scheduler.cancel(first);
        scheduler.cancel(second);
        final List<String> seen = List.of(order.toArray(new String[0])).subList(0, 300);
        int skipped = 0;
        int again = 0;
        for (int i = 0; i + 1 < seen.size(); ++i) {
            if (seen.get(i).equals("讓")) {
                ++skipped;
                again += seen.get(i + 1).equals("一") ? 1 : 0;
            }
        }
        assertTrue(skipped > 50, seen.toString());
        assertTrue(again > skipped * 3 / 4, seen.toString()); // 電腦停頓太久時由到期的時間排，偶爾會輪到另一個
    }

    /** 兩條執行緒，輕的區域在重的固定的那條上卡住時，重的由另一條執行。 */
    @Test
    void 有執行緒閒著時重的區域不會等別的區域做完() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(2);
        final Task heavy = new Task(0L, 0.6, System.nanoTime());
        scheduler.schedule(heavy);
        this.await(() -> scheduler.plan().home(0L) == 0);
        final AtomicBoolean blocked = new AtomicBoolean();
        final AtomicInteger during = new AtomicInteger();
        final Task light = new Task(1L, 0.01, System.nanoTime());
        light.during = () -> {
            if (Thread.currentThread().getName().equals("t0") && blocked.compareAndSet(false, true)) {
                final int before = heavy.ticks.get();
                // 排程器可能剛好送來喚醒，只呼叫一次會馬上結束
                for (final long until = System.nanoTime() + 1_000L * MILLI; until - System.nanoTime() > 0L; ) {
                    LockSupport.parkNanos(until - System.nanoTime());
                }
                during.set(heavy.ticks.get() - before);
            }
        };
        heavy.during = () -> LockSupport.parkNanos(3L * MILLI); // 讓輕的有機會用到固定的執行緒
        heavy.interval = light.interval = 4L * MILLI;
        scheduler.schedule(light);
        for (int i = 2; i < 6; ++i) {
            final Task other = new Task(i, 0.01, System.nanoTime());
            other.during = light.during;
            other.interval = MILLI;
            scheduler.schedule(other);
        }
        this.await(() -> during.get() > 0);
        assertTrue(during.get() >= 20, "卡住的一秒內重的只執行了 " + during.get() + " 次");
    }

    @Test
    void 中斷旗標不會留給下一個區域() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(1);
        final Task first = new Task(1L, 0.0, System.nanoTime());
        final Task second = new Task(2L, 0.0, System.nanoTime());
        final AtomicBoolean leaked = new AtomicBoolean();
        first.interval = second.interval = 0L; // 兩個都一直到期，中間不會睡
        first.during = () -> Thread.currentThread().interrupt();
        second.during = () -> leaked.compareAndSet(false, Thread.currentThread().isInterrupted());
        scheduler.schedule(first);
        scheduler.schedule(second);
        this.await(() -> second.ticks.get() > 200);
        assertFalse(leaked.get());
    }

    @Test
    void 執行期間取消再排定仍會執行() throws InterruptedException {
        final PlacedScheduler scheduler = this.start(2);
        final Task task = new Task(0L, 0.01, System.nanoTime());
        final AtomicBoolean once = new AtomicBoolean();
        final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        task.limit = 1; // 第一次結束時說不再執行，另一次由重新排定的執行
        task.during = () -> {
            if (once.compareAndSet(false, true)) {
                assertFalse(scheduler.cancel(task));
                cancelled.countDown();
            }
        };
        scheduler.schedule(task);
        cancelled.await();
        this.await(() -> task.ticks.get() == 1 && !task.running.get());
        Thread.sleep(5L);
        scheduler.schedule(task);
        this.await(() -> task.ticks.get() == 2);
    }

    @Test
    void 不能重複排定() {
        final PlacedScheduler scheduler = this.start(1);
        final Task task = new Task(0L, 0.0, System.nanoTime() + 60_000L * MILLI);
        scheduler.schedule(task);
        assertThrows(IllegalStateException.class, () -> scheduler.schedule(task));
        assertTrue(scheduler.cancel(task));
    }
}
