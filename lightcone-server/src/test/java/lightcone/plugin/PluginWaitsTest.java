package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import io.papermc.paper.threadedregions.scheduler.ScheduledWork;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import lightcone.config.LightConeConfig;
import lightcone.region.NotOwnedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 標示支援的外掛停下來等別人時，會不會讓別人先走，以及結果、例外和中斷是不是和原本相同。 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PluginWaitsTest {

    public interface Waits {
        Object join(CompletableFuture<?> future);
        Object get(CompletableFuture<?> future) throws Exception;
        Object get(Future<?> future) throws Exception;
        Object get(FutureTask<?> future) throws Exception;
        Object get(ListenableFuture<?> future) throws Exception;
        Object get(Future<?> future, long time, TimeUnit unit) throws Exception;
        Object get(CompletableFuture<?> future, long time, TimeUnit unit) throws Exception;
        void await(CountDownLatch latch) throws Exception;
        boolean await(CountDownLatch latch, long time, TimeUnit unit) throws Exception;
        void park(AtomicBoolean done);
        void parkNanos(AtomicBoolean done);
        Runnable parking(AtomicBoolean done);
        List<Object> joinAll(List<CompletableFuture<Object>> futures);
        Supplier<Object> bound(CompletableFuture<Object> future);
        Callable<Object> boundGet(Future<Object> future);
        Runnable task(CompletableFuture<Object> first, Consumer<Runnable> core, Supplier<CompletableFuture<Object>> second);
    }

    /** 編譯出來是外掛會有的樣子，載入時才改寫。 */
    public static final class Sample implements Waits {
        @Override public Object join(final CompletableFuture<?> future) { return future.join(); }
        @Override public Object get(final CompletableFuture<?> future) throws Exception { return future.get(); }
        @Override public Object get(final Future<?> future) throws Exception { return future.get(); }
        @Override public Object get(final FutureTask<?> future) throws Exception { return future.get(); }
        @Override public Object get(final ListenableFuture<?> future) throws Exception { return future.get(); }
        @Override public Object get(final Future<?> future, final long time, final TimeUnit unit) throws Exception { return future.get(time, unit); }
        @Override public Object get(final CompletableFuture<?> future, final long time, final TimeUnit unit) throws Exception { return future.get(time, unit); }
        @Override public void await(final CountDownLatch latch) throws Exception { latch.await(); }
        @Override public boolean await(final CountDownLatch latch, final long time, final TimeUnit unit) throws Exception { return latch.await(time, unit); }

        @Override
        public void park(final AtomicBoolean done) {
            while (!done.get()) {
                LockSupport.park(this);
            }
        }

        @Override
        public void parkNanos(final AtomicBoolean done) {
            while (!done.get()) {
                LockSupport.parkNanos(100_000L);
            }
        }

        @Override public Runnable parking(final AtomicBoolean done) { return () -> this.park(done); }

        @Override
        public List<Object> joinAll(final List<CompletableFuture<Object>> futures) {
            final Function<CompletableFuture<Object>, Object> join = CompletableFuture::join;
            return futures.stream().map(join).toList();
        }

        @Override public Supplier<Object> bound(final CompletableFuture<Object> future) { return future::join; }
        @Override public Callable<Object> boundGet(final Future<Object> future) { return future::get; }

        /** 先直接等一次，再呼叫核心；核心做到一半時通知外掛，這時又等一次。 */
        @Override
        public Runnable task(final CompletableFuture<Object> first, final Consumer<Runnable> core, final Supplier<CompletableFuture<Object>> second) {
            return () -> {
                first.join();
                core.accept(() -> second.get().join());
            };
        }
    }

    /** 呼叫父類別的版本。 */
    public static final class Custom extends CompletableFuture<Object> {
        @Override
        public Object join() {
            return super.join();
        }
    }

    private interface Body {
        void run() throws Exception;
    }

    @TempDir
    Path dir;

    private static byte[] code(final Class<?> type) throws IOException {
        try (InputStream in = type.getClassLoader().getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }


    private static Waits sample() throws Exception {
        final byte[] code = WaitCalls.rewrite("Native", code(Sample.class));
        assertTrue(new String(code, StandardCharsets.ISO_8859_1).contains("lightcone/plugin/PluginWaits"));
        return (Waits)new ClassLoader(PluginWaitsTest.class.getClassLoader()) {
            Class<?> define() {
                return this.defineClass(Sample.class.getName(), code, 0, code.length);
            }
        }.define().getConstructor().newInstance();
    }

    private void configure(final boolean yield) throws Exception {
        final Path file = this.dir.resolve(yield + ".yml");
        Files.writeString(file, "plugins:\n  borrow-regions: true\n  yield-while-waiting: " + yield + "\n");
        LightConeConfig.load(file);
    }

    private static void active(final boolean value) throws Exception {
        final Field active = PluginTiers.class.getDeclaredField("active");
        active.setAccessible(true);
        active.setBoolean(null, value);
    }

    @BeforeEach
    void start() throws Exception {
        this.configure(true);
        active(true);
        PluginWaits.newPatience = () -> StopPatience.toResume(java.util.Map.of("app", "別的外掛")); // 測試裡沒有外掛清單
    }

    @AfterEach
    void stop() throws Exception {
        active(false);
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
        PluginWaits.newPatience = StopPatience::toResume;
    }

    private record Unit(Thread thread, CompletableFuture<Void> done) {
        void join() throws Exception {
            this.done.get(20L, TimeUnit.SECONDS);
        }
    }

    private static Unit unit(final Object region, final Body body) {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        final TickThread thread = new TickThread(() -> {
            try {
                RegionAccess.beginRegion(null, region);
                try {
                    body.run();
                } finally {
                    RegionAccess.releaseBorrowed();
                    RegionAccess.endRegion();
                }
                done.complete(null);
            } catch (final Throwable thrown) {
                done.completeExceptionally(thrown);
            }
        }, region.toString());
        thread.start();
        return new Unit(thread, done);
    }

    /** 排隊的外掛做完一件事才算數。 */
    private static Unit queued(final Object region, final Body body) {
        return unit(region, () -> {
            PluginCalls.GATE.enter("排隊");
            try {
                body.run();
            } finally {
                PluginCalls.GATE.exit();
            }
        });
    }

    private static void hold() {
        PluginCalls.GATE.keepToken("Native", 5_000_000_000L);
        assertTrue(PluginCalls.GATE.hasToken());
    }

    private static void eachWait(final Waits waits, final java.util.function.Consumer<Runnable> other, final Runnable after) throws Exception {
        final List<Body> kinds = new ArrayList<>();
        final Object value = new Object();
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.join(future));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.get(future));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.get((Future<?>)future));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.get(future, 10L, TimeUnit.SECONDS));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.get((Future<?>)future, 10L, TimeUnit.SECONDS));
        });
        kinds.add(() -> {
            final FutureTask<Object> task = new FutureTask<>(() -> value);
            other.accept(task);
            assertSame(value, waits.get(task));
        });
        kinds.add(() -> {
            final SettableFuture<Object> future = SettableFuture.create();
            other.accept(() -> future.set(value));
            assertSame(value, waits.get((ListenableFuture<?>)future));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertEquals(List.of(value, value), waits.joinAll(List.of(future, future)));
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.bound(future).get());
        });
        kinds.add(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            other.accept(() -> future.complete(value));
            assertSame(value, waits.boundGet(future).call());
        });
        kinds.add(() -> {
            final CountDownLatch latch = new CountDownLatch(1);
            other.accept(latch::countDown);
            waits.await(latch);
        });
        kinds.add(() -> {
            final CountDownLatch latch = new CountDownLatch(1);
            other.accept(latch::countDown);
            assertTrue(waits.await(latch, 10L, TimeUnit.SECONDS));
        });
        kinds.add(() -> {
            final AtomicBoolean done = new AtomicBoolean();
            final Thread me = Thread.currentThread();
            other.accept(() -> {
                done.set(true);
                LockSupport.unpark(me);
            });
            waits.park(done);
        });
        kinds.add(() -> {
            final AtomicBoolean done = new AtomicBoolean();
            other.accept(() -> done.set(true));
            waits.parkNanos(done);
        });
        for (int i = 0; i < kinds.size(); ++i) {
            final long start = System.nanoTime();
            kinds.get(i).run();
            final long millis = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(millis < 5_000L, "第 " + i + " 種等法花了 " + millis + " 毫秒");
            after.run();
        }
    }

    @Test
    void 拿著權杖停下來等時讓排隊的外掛先走() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            eachWait(waits, done -> queued("乙", done::run), () -> assertTrue(PluginCalls.GATE.hasToken()));
        }).join();
    }

    @Test
    void 持有獨占停下來等時別的區域可以執行() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            PluginCalls.GATE.touchForeign("丙");
            assertTrue(PluginCalls.GATE.isExclusive());
            eachWait(waits, done -> unit("乙", done::run), () -> {
                assertTrue(PluginCalls.GATE.hasToken());
                assertTrue(PluginCalls.GATE.isExclusive());
            });
        }).join();
    }

    @Test
    void 有人要停住所有區域時不必等停下來等的人() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> eachWait(waits, done -> unit("乙", () -> {
            PluginCalls.GATE.enterExclusive("排隊");
            done.run();
            PluginCalls.GATE.exitExclusive();
        }), () -> assertFalse(PluginCalls.GATE.isExclusive()))).join();
    }

    @Test
    void 等權杖時被存取過再停下來等() throws Exception {
        final Waits waits = sample();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final Unit first = unit("丙", () -> {
            PluginCalls.GATE.enter("排隊");
            entered.countDown();
            go.await();
            PluginCalls.GATE.touchForeign("甲");
            PluginCalls.GATE.exit();
        });
        entered.await();
        final Unit waiter = unit("甲", () -> {
            hold();
            eachWait(waits, done -> queued("乙", done::run), () -> assertTrue(PluginCalls.GATE.hasToken()));
        });
        while (!PluginCalls.GATE.dump().contains("甲［QUEUED")) {
            Thread.sleep(1L);
        }
        go.countDown();
        first.join();
        waiter.join();
    }

    /** 拿著權杖的人卡在停下來等的人手上的鎖，而要做那件事的人又在等權杖。 */
    @Test
    void 拿著鎖停下來等() throws Exception {
        final Waits waits = sample();
        for (int i = 0; i < 5; ++i) {
            final ReentrantLock lock = new ReentrantLock();
            final CountDownLatch locked = new CountDownLatch(1);
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final Unit waiter = unit("甲", () -> {
                lock.lock();
                locked.countDown();
                try {
                    assertEquals("好", waits.join(future));
                } finally {
                    lock.unlock();
                }
            });
            locked.await();
            final Unit holder = queued("乙", () -> {
                lock.lock();
                lock.unlock();
            });
            while (!lock.hasQueuedThreads()) {
                Thread.sleep(1L);
            }
            final Unit worker = queued("丙", () -> future.complete("好"));
            waiter.join();
            holder.join();
            worker.join();
        }
    }

    /** 原本就停住大家的，醒來之後外掛可能要把東西放回別的區域，所以別人只是忙碌或睡一下時都要拿回獨占。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 別的區域只是忙碌或睡眠時一定拿回獨占(final boolean sleeps) throws Exception {
        final Waits waits = sample();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        final List<Unit> others = new ArrayList<>();
        final AtomicBoolean finished = new AtomicBoolean();
        unit("甲", () -> {
            hold();
            PluginCalls.GATE.touchForeign("乙");
            others.add(unit("乙", () -> {
                future.complete("好");
                if (sleeps) {
                    Thread.sleep(6_500L); // 比沒有期限的等待放棄得還久
                }
                for (final long start = System.nanoTime(); !sleeps && System.nanoTime() - start < 6_500_000_000L; ) {
                    Thread.onSpinWait(); // 沒有安全點的長工作
                }
                finished.set(true);
            }));
            assertEquals("好", waits.join(future));
            assertTrue(finished.get(), "乙還沒做完，甲就繼續了"); // 乙離開協調器之後才會設定 done
            assertTrue(PluginCalls.GATE.isExclusive());
            assertFalse(PluginContext.current().gaveUp);
        }).join();
        others.getFirst().join();
    }

    /** 沒有改寫的等待看不到，兩邊又互相等的話，不放棄就會一直停住所有區域。 */
    @Test
    void 別的區域停在外掛自己的等待裡時放棄() throws Exception {
        final Waits waits = sample();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        final java.util.concurrent.BlockingQueue<Object> queue = new java.util.concurrent.LinkedBlockingQueue<>();
        final List<Unit> others = new ArrayList<>();
        final long[] millis = {0L};
        unit("甲", () -> {
            hold();
            PluginCalls.GATE.touchForeign("乙");
            others.add(unit("丙", () -> {
                future.complete("好");
                assertEquals("放", queue.take());
            }));
            final long start = System.nanoTime();
            assertEquals("好", waits.join(future));
            millis[0] = (System.nanoTime() - start) / 1_000_000L;
            assertFalse(PluginCalls.GATE.isExclusive());
            assertTrue(PluginCalls.GATE.hasToken());
            assertTrue(PluginContext.current().gaveUp, "之後不可以再存取借過的區域");
            queue.add("放");
        }).join();
        others.getFirst().join();
        assertTrue(millis[0] >= 5_000L && millis[0] < 7_000L, "花了 " + millis[0] + " 毫秒");
        queued("乙", () -> {}).join();
    }

    /**
     * 排程的工作先等一次，核心沒有做到一半，別人可以存取它的區域；緊接著呼叫核心，核心做到一半時通知外掛，外掛又等一次。兩次隔得再近，第二次都
     * 不可以沿用第一次的判斷。
     */
    @Test
    void 緊接著再等一次時重新判斷核心有沒有做到一半() throws Exception {
        final Waits waits = sample();
        final long limit = PluginCalls.GATE.midwayLimit;
        PluginCalls.GATE.midwayLimit = 20_000_000L;
        try {
            for (int i = 0; i < 20; ++i) {
                final AtomicBoolean halfway = new AtomicBoolean();
                final AtomicBoolean reached = new AtomicBoolean();
                final List<Unit> others = new ArrayList<>();
                final CompletableFuture<Object> first = new CompletableFuture<>();
                final CompletableFuture<Object> second = new CompletableFuture<>();
                first.completeOnTimeout("好", 2L, TimeUnit.MILLISECONDS);
                unit("甲", () -> ScheduledWork.run(waits.task(first, listener -> {
                    halfway.set(true);
                    listener.run();
                    halfway.set(false);
                }, () -> {
                    others.add(queued("乙", () -> {
                        try {
                            PluginCalls.GATE.touchForeign("甲");
                            reached.set(halfway.get());
                        } catch (final CrossRegionConflictException expected) {
                            // 核心做到一半，沒有等到
                        } finally {
                            second.complete("好");
                        }
                    }));
                    return second;
                }))).join();
                others.getFirst().join();
                assertFalse(reached.get(), "第 " + i + " 次：核心做到一半時被別人存取");
            }
        } finally {
            PluginCalls.GATE.midwayLimit = limit;
        }
    }

    /** 等完、還沒拿回獨占時就丟出例外的話，也要先拿回來才能丟出去：區域不可以在別人以為它停著的時候繼續執行。 */
    @Test
    void 準備拿回獨占時丟出例外也會拿回來() throws Exception {
        final Waits waits = sample();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        PluginWaits.newPatience = () -> {
            throw new OutOfMemoryError("測試");
        };
        unit("甲", () -> {
            hold();
            PluginCalls.GATE.touchForeign("乙");
            final Unit other = unit("乙", () -> future.complete("好"));
            assertEquals("測試", assertThrows(OutOfMemoryError.class, () -> waits.join(future)).getMessage());
            assertTrue(PluginCalls.GATE.isExclusive());
            assertTrue(PluginCalls.GATE.dump().contains("甲［RUNNING"), PluginCalls.GATE::dump);
            other.join();
        }).join();
    }

    /**
     * 外掛查完條件才呼叫 {@code park}，而協調器正好被別人用著：搶不到時也是用 {@code LockSupport.park} 等，這時有人叫醒它的話，這次叫醒就被用掉了。
     * 之後不會再有人叫它，所以不可以一直睡下去。
     */
    @Test
    void 叫醒剛好被協調器的鎖用掉時也會醒來() throws Exception {
        final Waits waits = sample();
        final Field field = PluginGate.class.getDeclaredField("mutex");
        field.setAccessible(true);
        final AbstractQueuedSynchronizer mutex = (AbstractQueuedSynchronizer)field.get(PluginCalls.GATE);
        final AtomicBoolean done = new AtomicBoolean();
        final CountDownLatch began = new CountDownLatch(1);
        final CountDownLatch held = new CountDownLatch(1);
        final Unit waiter = unit("甲", () -> {
            began.countDown();
            held.await();
            waits.park(done);
        });
        began.await();
        mutex.acquire(1);
        try {
            held.countDown();
            while (!mutex.getQueuedThreads().contains(waiter.thread) || waiter.thread.getState() != Thread.State.WAITING) {
                Thread.sleep(1L);
            }
            done.set(true);
            LockSupport.unpark(waiter.thread);
            while (waiter.thread.getState() != Thread.State.WAITING) { // 沒有搶到，又睡著了
                Thread.sleep(1L);
            }
            Thread.sleep(20L);
        } finally {
            mutex.release(1);
        }
        try {
            waiter.done.get(3L, TimeUnit.SECONDS);
        } catch (final TimeoutException e) {
            LockSupport.unpark(waiter.thread);
            throw new AssertionError("條件已經成立，卻一直睡著", e);
        }
    }

    /** 在 Paper 上，排隊的外掛停下來等的期間主執行緒也停著，別的外掛不會執行。 */
    @Test
    void 外層是排隊的外掛時不讓() throws Exception {
        final Waits waits = sample();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        final List<Unit> others = new ArrayList<>();
        unit("甲", () -> {
            PluginCalls.GATE.enter("排隊");
            PluginContext.current().mode = PluginContext.QUEUED_CODE;
            try {
                others.add(queued("乙", () -> future.complete("好")));
                assertThrows(TimeoutException.class, () -> waits.get(future, 400L, TimeUnit.MILLISECONDS));
                assertFalse(future.isDone());
            } finally {
                PluginCalls.GATE.exit();
            }
        }).join();
        others.getFirst().join();
        assertTrue(future.isDone());
    }

    /** 很快就等到的話什麼都不交出去，外掛先前讀到的狀態不會變。 */
    @Test
    void 很快就等到時不讓() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            final long before = PluginCalls.GATE.overtakes();
            final Unit other = queued("乙", () -> {});
            final CompletableFuture<Object> future = new CompletableFuture<>();
            Thread.startVirtualThread(() -> {
                LockSupport.parkNanos(5_000_000L);
                future.complete("好");
            });
            assertEquals("好", waits.join(future));
            assertFalse(other.done.isDone());
            assertEquals(before, PluginCalls.GATE.overtakes());
        }).join();
    }

    @Test
    void 讓過之後會知道先前讀到的狀態可能變了() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            final long before = PluginCalls.GATE.overtakes();
            final CompletableFuture<Object> future = new CompletableFuture<>();
            queued("乙", () -> future.complete("好"));
            waits.join(future);
            assertTrue(PluginCalls.GATE.overtakes() > before);
        }).join();
    }

    @Test
    void 例外和原本相同() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            final IOException cause = new IOException("壞了");
            for (final boolean fast : new boolean[] {true, false}) {
                final Function<Body, Object> other = body -> {
                    final Unit unit = queued("乙", body);
                    if (fast) {
                        // 事先就做完，不需要等
                        RegionAccess.safepoint();
                        try {
                            unit.join();
                        } catch (final Exception e) {
                            throw new AssertionError(e);
                        }
                        hold();
                    }
                    return unit;
                };
                final CompletableFuture<Object> failed = new CompletableFuture<>();
                other.apply(() -> failed.completeExceptionally(cause));
                assertSame(cause, assertThrows(CompletionException.class, () -> waits.join(failed)).getCause());
                assertSame(cause, assertThrows(ExecutionException.class, () -> waits.get(failed)).getCause());
                final CompletableFuture<Object> timed = new CompletableFuture<>();
                other.apply(() -> timed.completeExceptionally(cause));
                assertSame(cause, assertThrows(ExecutionException.class, () -> waits.get(timed, 10L, TimeUnit.SECONDS)).getCause());
                final CompletableFuture<Object> cancelled = new CompletableFuture<>();
                other.apply(() -> cancelled.cancel(false));
                assertThrows(CancellationException.class, () -> waits.join(cancelled));
                assertThrows(CancellationException.class, () -> waits.get(cancelled));
                final FutureTask<Object> task = new FutureTask<>(() -> {
                    throw cause;
                });
                other.apply(task::run);
                assertSame(cause, assertThrows(ExecutionException.class, () -> waits.get(task)).getCause());
            }
            assertThrows(NullPointerException.class, () -> waits.join(null));
            assertThrows(NullPointerException.class, () -> waits.get(new CompletableFuture<>(), 1L, null));
        }).join();
    }

    @Test
    void 時間到了就放棄() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            hold();
            for (final long millis : new long[] {-1L, 0L, 10L, 200L}) {
                final long start = System.nanoTime();
                assertThrows(TimeoutException.class, () -> waits.get(new CompletableFuture<>(), millis, TimeUnit.MILLISECONDS));
                assertFalse(waits.await(new CountDownLatch(1), millis, TimeUnit.MILLISECONDS));
                final long took = (System.nanoTime() - start) / 1_000_000L;
                assertTrue(took >= Math.max(0L, millis) * 2L && took < millis * 2L + 500L, millis + " 毫秒等了 " + took);
            }
        }).join();
    }

    @Test
    void 中斷和原本相同() throws Exception {
        final Waits waits = sample();
        for (final long delay : new long[] {0L, 10L, 200L}) {
            unit("甲", () -> {
                hold();
                final Thread me = Thread.currentThread();
                final Runnable interrupt = () -> {
                    if (delay == 0L) {
                        me.interrupt();
                    } else {
                        Thread.startVirtualThread(() -> {
                            LockSupport.parkNanos(delay * 1_000_000L);
                            me.interrupt();
                        });
                    }
                };
                interrupt.run();
                assertThrows(InterruptedException.class, () -> waits.get(new CompletableFuture<>()));
                assertFalse(Thread.interrupted());
                interrupt.run();
                assertThrows(InterruptedException.class, () -> waits.get(new CompletableFuture<>(), 10L, TimeUnit.SECONDS));
                assertFalse(Thread.interrupted());
                interrupt.run();
                assertThrows(InterruptedException.class, () -> waits.await(new CountDownLatch(1)));
                assertFalse(Thread.interrupted());
                // join 不理會中斷，等到之後旗標還在
                final CompletableFuture<Object> future = new CompletableFuture<>();
                queued("乙", () -> {
                    Thread.sleep(250L);
                    future.complete("好");
                });
                interrupt.run();
                assertEquals("好", waits.join(future));
                assertTrue(Thread.interrupted());
                assertTrue(PluginCalls.GATE.hasToken());
            }).join();
        }
    }

    @Test
    void 不在工作單位裡直接用原本的方法() throws Exception {
        final Waits waits = sample();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            LockSupport.parkNanos(100_000_000L);
            future.complete("好");
        });
        assertEquals("好", waits.join(future));
        assertEquals("好", waits.get(future));
    }

    @Test
    void 不需要時一個位元組都不改() throws Exception {
        final byte[] code = code(Sample.class);
        final byte[] plain = code(Waits.class);
        final byte[] custom = code(Custom.class);
        assertNotSame(code, WaitCalls.rewrite("Native", code));
        assertSame(plain, WaitCalls.rewrite("Native", plain));
        assertSame(custom, WaitCalls.rewrite("Native", custom)); // 呼叫父類別的版本，換掉會變成呼叫自己
        this.configure(false);
        assertSame(code, WaitCalls.rewrite("Native", code));
        this.configure(true);
        active(false);
        assertSame(code, WaitCalls.rewrite("Native", code));
    }

    @Test
    void 函式庫載入類別時才決定要不要改寫() throws Exception {
        final Path jar = this.dir.resolve("library.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (final String name : List.of("sample/First", "sample/Second")) {
                out.putNextEntry(new JarEntry(name + ".class"));
                out.write(PluginEnvironmentTest.renamed(Sample.class, name));
            }
        }
        active(false); // Paper 格式的外掛登記時，後面有沒有排隊的外掛還不知道
        try (URLClassLoader loader = new RewritingLoader(new URL[] {jar.toUri().toURL()}, PluginWaitsTest.class.getClassLoader(), true)) {
            final Waits first = (Waits)loader.loadClass("sample.First").getConstructor().newInstance();
            active(true);
            final Waits second = (Waits)loader.loadClass("sample.Second").getConstructor().newInstance();
            unit("甲", () -> {
                hold();
                final CompletableFuture<Object> future = new CompletableFuture<>();
                queued("乙", () -> future.complete("好"));
                assertThrows(TimeoutException.class, () -> first.get(future, 300L, TimeUnit.MILLISECONDS));
                assertEquals("好", second.get(future, 10L, TimeUnit.SECONDS));
            }).join();
            assertInstanceOf(URLClassLoader.class, second.getClass().getClassLoader());
        }
    }

    /** 同一個事件也有排隊的監聽者時，整個事件都算在排隊裡。輪到標示支援的監聽者時還是可以讓，排隊的監聽者和它呼叫的程式碼不行。 */
    @Test
    void 事件裡輪到標示支援的監聽者時可以讓() throws Exception {
        final Waits waits = sample();
        unit("甲", () -> {
            final PluginContext context = PluginContext.current();
            PluginCalls.GATE.enter("排隊");
            context.depth = 1;
            try {
                eachWait(waits, done -> queued("乙", done::run), () -> assertTrue(PluginCalls.GATE.hasToken()));
                context.mode = PluginContext.QUEUED_CODE;
                final CompletableFuture<Object> future = new CompletableFuture<>();
                queued("乙", () -> future.complete("好"));
                assertThrows(TimeoutException.class, () -> waits.get(future, 200L, TimeUnit.MILLISECONDS));
            } finally {
                context.mode = 0;
                context.depth = 0;
                PluginCalls.GATE.exit();
            }
        }).join();
    }

    private static final long ENDLESS_MILLIS = 300L;

    /** 甲存取過乙之後，核心通知外掛，外掛在裡面執行 {@code body}。{@code visits} 為 false 時沒有存取過別的區域。 */
    private static Unit inEvent(final boolean visits, final Body body) {
        return unit("甲", () -> {
            hold();
            if (visits) {
                PluginCalls.GATE.touchForeign("乙");
                PluginContext.current().retained = true;
            }
            final PluginCalls.Scope scope = PluginCalls.held();
            try {
                body.run();
            } finally {
                PluginCalls.exit(scope);
            }
        });
    }

    private static long millisSince(final long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }

    private static void sleep(final long millis) {
        for (long end = System.nanoTime() + millis * 1_000_000L, left; (left = end - System.nanoTime()) > 0L; ) {
            LockSupport.parkNanos(left);
        }
    }

    private static void later(final long millis, final Runnable done) {
        Thread.startVirtualThread(() -> {
            sleep(millis);
            done.run();
        });
    }

    private void shortened(final Body body) throws Exception {
        assertEquals(TimeUnit.SECONDS.toNanos(30L), PluginWaits.endlessNanos);
        assertEquals(StopPatience.LIMIT_NANOS, PluginWaits.endlessNanos);
        PluginWaits.endlessNanos = ENDLESS_MILLIS * 1_000_000L;
        try {
            body.run();
        } finally {
            PluginWaits.endlessNanos = StopPatience.LIMIT_NANOS;
        }
    }

    /** 乙的工作要等甲做完才會開始，甲又一直等它：到時間就放棄，之後甲還可以把東西放回乙，乙在甲結束之後繼續執行。 */
    @Test
    void 停著先前存取過的區域時沒有期限的等待會放棄() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean done = new AtomicBoolean();
            final AtomicBoolean ended = new AtomicBoolean();
            final CountDownLatch waiting = new CountDownLatch(1);
            final Unit first = inEvent(true, () -> {
                final List<Body> kinds = List.of(
                    () -> waits.join(future), () -> waits.get(future), () -> waits.get((Future<?>)future), () -> waits.get(new FutureTask<>(() -> "好")),
                    () -> waits.get((ListenableFuture<?>)SettableFuture.create()), () -> waits.get(future, Long.MAX_VALUE, TimeUnit.DAYS),
                    () -> waits.await(latch), () -> waits.park(done));
                waiting.countDown();
                for (int i = 0; i < kinds.size(); ++i) {
                    final String name = "第 " + i + " 種等法";
                    final long start = System.nanoTime();
                    final String message = assertThrows(NotOwnedException.class, kinds.get(i)::run, name).getMessage();
                    final long millis = millisSince(start);
                    assertTrue(millis >= ENDLESS_MILLIS && millis < 5_000L, name + "花了 " + millis + " 毫秒");
                    assertTrue(message.contains(Sample.class.getName() + " 第 "), message);
                    assertTrue(message.contains(i < 6 ? "Future" : i == 6 ? "CountDownLatch" : Sample.class.getName()), message);
                    assertTrue(PluginCalls.GATE.isExclusive(), name);
                    assertTrue(PluginCalls.GATE.mayAccess("乙"), name);
                    assertFalse(PluginContext.current().gaveUp, name);
                    assertFalse(future.isDone(), name + "：乙提早執行了");
                }
                ended.set(true);
            });
            waiting.await();
            final AtomicBoolean early = new AtomicBoolean();
            final Unit second = unit("乙", () -> {
                early.set(!ended.get());
                future.complete("好");
                latch.countDown();
                done.set(true);
            });
            first.join();
            second.join();
            assertEquals("好", future.join());
            assertFalse(early.get(), "乙提早執行了");
        });
    }

    /** 只有先前存取過的區域停著時才放棄：沒有存取過、通知開始之後才自己存取的，等多久都可以。 */
    @ParameterizedTest
    @ValueSource(strings = {"沒有存取過", "通知之後才存取"})
    void 沒有停著別的區域時等多久都不放棄(final String kind) throws Exception {
        final Waits waits = sample();
        this.shortened(() -> {
            final Body body = () -> {
                if (kind.equals("通知之後才存取")) {
                    PluginCalls.GATE.touchForeign("乙");
                    PluginContext.current().retained = true;
                }
                final CompletableFuture<Object> future = new CompletableFuture<>();
                later(3L * ENDLESS_MILLIS, () -> future.complete("好"));
                assertEquals("好", waits.join(future));
                final CountDownLatch latch = new CountDownLatch(1);
                later(3L * ENDLESS_MILLIS, latch::countDown);
                waits.await(latch);
                final AtomicBoolean done = new AtomicBoolean();
                final Thread me = Thread.currentThread();
                later(3L * ENDLESS_MILLIS, () -> {
                    done.set(true);
                    LockSupport.unpark(me);
                });
                waits.park(done);
            };
            inEvent(false, body).join();
        });
    }

    /** 同一個工作單位先前存取過乙，之後排程器執行外掛的工作，它直接等乙：核心沒有做到一半，乙可以執行，等多久都不放棄。 */
    @Test
    void 直接從排程的工作等先前存取過的區域時等得到() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final CountDownLatch waiting = new CountDownLatch(1);
            final Unit first = inEvent(true, () -> {
                assertFalse(PluginCalls.halfway(PluginContext.current()).isEmpty());
                waiting.countDown();
                ScheduledWork.run(waits.task(future, core -> {}, () -> null)); // 中間不可以有伺服器的其他類別
                assertEquals("好", future.join());
                assertTrue(PluginCalls.GATE.isExclusive());
            });
            waiting.await();
            final Unit second = unit("乙", () -> {
                sleep(3L * ENDLESS_MILLIS);
                future.complete("好");
            });
            first.join();
            second.join();
        });
    }

    /** 有期限的等待照外掛自己的期限，比上限久也一樣：等得到就拿到結果，等不到就是原本的 {@link TimeoutException}。 */
    @Test
    void 停著先前存取過的區域時有期限的等待照原本的期限() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> inEvent(true, () -> {
            final long limit = 3L * ENDLESS_MILLIS;
            final List<Body> late = List.of(
                () -> assertThrows(TimeoutException.class, () -> waits.get(new CompletableFuture<>(), limit, TimeUnit.MILLISECONDS)),
                () -> assertThrows(TimeoutException.class, () -> waits.get((Future<?>)new CompletableFuture<>(), limit, TimeUnit.MILLISECONDS)),
                () -> assertFalse(waits.await(new CountDownLatch(1), limit, TimeUnit.MILLISECONDS)));
            for (final Body each : late) {
                final long start = System.nanoTime();
                each.run();
                final long millis = millisSince(start);
                assertTrue(millis >= limit && millis < limit + 3_000L, millis + " 毫秒");
            }
            final CompletableFuture<Object> future = new CompletableFuture<>();
            later(limit, () -> future.complete("好"));
            assertEquals("好", waits.get(future, 20L, TimeUnit.SECONDS));
            final AtomicBoolean done = new AtomicBoolean();
            later(limit, () -> done.set(true));
            waits.parkNanos(done);
        }).join());
    }

    /** 每次等的都不同，只是接得很近：前面等過的時間不可以算進來。 */
    @Test
    void 上限只算同一次沒有期限的等待() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> {
            for (int i = 0; i < 5; ++i) {
                inEvent(true, () -> {
                    final Thread me = Thread.currentThread();
                    final AtomicBoolean done = new AtomicBoolean();
                    final CompletableFuture<Object> future = new CompletableFuture<>();
                    later(ENDLESS_MILLIS * 2L / 3L, () -> future.complete("好"));
                    later(ENDLESS_MILLIS * 4L / 3L, () -> {
                        done.set(true);
                        LockSupport.unpark(me);
                    });
                    assertEquals("好", waits.join(future));
                    waits.park(done);
                    done.set(false);
                    later(ENDLESS_MILLIS * 4L / 3L, () -> done.set(true));
                    waits.parkNanos(done);
                    done.set(false);
                    later(ENDLESS_MILLIS * 2L / 3L, () -> {
                        done.set(true);
                        LockSupport.unpark(me);
                    });
                    waits.park(done);
                    final CompletableFuture<Object> last = new CompletableFuture<>();
                    later(ENDLESS_MILLIS * 2L / 3L, () -> last.complete("好"));
                    assertEquals("好", waits.join(last));
                    waits.park(unparkedAfter(ENDLESS_MILLIS * 2L / 3L));
                }).join();
            }
        });
    }

    private static AtomicBoolean unparkedAfter(final long millis) {
        final Thread me = Thread.currentThread();
        final AtomicBoolean done = new AtomicBoolean();
        later(millis, () -> {
            done.set(true);
            LockSupport.unpark(me);
        });
        return done;
    }

    /** 直接從排程的工作等的時候沒有停著別的區域，等多久都不算；緊接著在做到一半時又等，要從頭計時。 */
    @Test
    void 沒有停著別的區域的等待不算進之後的上限() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> inEvent(true, () -> {
            for (int i = 0; i < 3; ++i) {
                ScheduledWork.run(waits.parking(unparkedAfter(2L * ENDLESS_MILLIS))); // 中間不可以有伺服器的其他類別
                final AtomicBoolean done = unparkedAfter(ENDLESS_MILLIS / 2L);
                PluginContext.current().waitEnded = System.nanoTime(); // 本機再忙，也算是緊接著
                waits.park(done);
            }
        }).join());
    }

    /** 核心接連通知好幾次，或在通知的途中又通知一次：每次等的都不是同一件事，停著的區域也可能不同。 */
    @Test
    void 每次通知各自計算上限() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> inEvent(true, () -> {
            waits.park(unparkedAfter(ENDLESS_MILLIS * 2L / 3L));
            for (int i = 0; i < 4; ++i) {
                if (i == 2) {
                    PluginCalls.GATE.touchForeign("丙");
                }
                final PluginCalls.Scope scope = PluginCalls.held();
                try {
                    final AtomicBoolean done = unparkedAfter(ENDLESS_MILLIS * 2L / 3L);
                    PluginContext.current().waitEnded = System.nanoTime();
                    waits.park(done);
                } finally {
                    PluginCalls.exit(scope);
                }
            }
        }).join());
    }

    /** 時間到的時候權杖在別人手上，要先等他歸還；這時等的事做完了，就照常拿到結果。 */
    @Test
    void 拿回權利的途中等到了就不算放棄() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> {
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final CountDownLatch waiting = new CountDownLatch(1);
            final Unit first = inEvent(true, () -> {
                waiting.countDown();
                assertEquals("好", waits.join(future));
                assertTrue(PluginCalls.GATE.isExclusive());
            });
            waiting.await();
            final Unit second = queued("丙", () -> {
                sleep(3L * ENDLESS_MILLIS);
                future.complete("好");
            });
            first.join();
            second.join();
        });
    }

    /** 關閉伺服器途中也會放棄，兩邊的區域都能結束。 */
    @Test
    void 關閉伺服器途中沒有期限的等待也會放棄() throws Exception {
        final Waits waits = sample();
        final Field closed = PluginGate.class.getDeclaredField("closed");
        closed.setAccessible(true);
        this.shortened(() -> {
            try {
                final CountDownLatch waiting = new CountDownLatch(1);
                final Unit first = inEvent(true, () -> {
                    waiting.countDown();
                    final long start = System.nanoTime();
                    assertThrows(NotOwnedException.class, () -> waits.join(new CompletableFuture<>()));
                    assertTrue(millisSince(start) >= ENDLESS_MILLIS);
                });
                waiting.await();
                final Unit second = unit("乙", () -> {});
                sleep(ENDLESS_MILLIS / 2L);
                PluginCalls.GATE.close();
                first.join();
                second.join();
            } finally {
                closed.setBoolean(PluginCalls.GATE, false);
            }
        });
    }

    /** 放棄之後外掛又接著等：是新的一次，要重新計時，不可以一呼叫就放棄。一開始就用 {@code park} 等的也一樣。 */
    @Test
    void 放棄之後再等要重新計時() throws Exception {
        final Waits waits = sample();
        this.shortened(() -> inEvent(true, () -> {
            for (int i = 0; i < 3; ++i) {
                final long start = System.nanoTime();
                assertThrows(NotOwnedException.class, () -> waits.park(new AtomicBoolean()));
                final long millis = millisSince(start);
                assertTrue(millis >= ENDLESS_MILLIS, "第 " + i + " 次只等了 " + millis + " 毫秒");
            }
        }).join());
    }

    /** 沒有期限的 {@code park} 剛超過上限就等到了，緊接著的有期限的等待是另一次。 */
    @Test
    void 超過上限才等到之後可以做有期限的等待() throws Exception {
        this.shortened(() -> {
            PluginWaits.endlessNanos = 2_000_000L;
            inEvent(true, () -> {
                for (int i = 0; i < 10; ++i) {
                    PluginWaits.park(); // 一段就超過上限
                    PluginWaits.parkNanos(100_000L);
                }
            }).join();
        });
    }

    /** 做完了，但拿不回獨占：和 {@code join} 相同，{@code park} 照常結束，不丟例外，之後才不可以再存取別的區域。 */
    @Test
    void 拿不回獨占時停下來的方法照常結束() throws Exception {
        final Waits waits = sample();
        final AtomicBoolean done = new AtomicBoolean();
        final CountDownLatch release = new CountDownLatch(1);
        final List<Unit> others = new ArrayList<>();
        unit("甲", () -> {
            hold();
            PluginCalls.GATE.touchForeign("乙");
            final Thread me = Thread.currentThread();
            others.add(unit("丙", () -> {
                done.set(true);
                LockSupport.unpark(me);
                release.await();
            }));
            waits.park(done);
            assertFalse(PluginCalls.GATE.isExclusive());
            assertTrue(PluginContext.current().gaveUp);
            release.countDown();
        }).join();
        others.getFirst().join();
    }
}
