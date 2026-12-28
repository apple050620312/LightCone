package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lightcone.config.TestGlobals;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 外掛無限呼叫自己而把堆疊用完時，不論停在哪一步，記帳都要維持完整。每一種深度都試一次。 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StackRoomTest {

    private static final long SMALL_STACK = 512L * 1024L;
    /** 每一層編譯後約 16 位元組，要比確認時預留的空間再多一些。 */
    private static final int LAST_FRAMES = 2000;

    @BeforeAll
    static void prepare() throws Exception {
        TestGlobals.prepare();
        active(true);
    }

    @AfterAll
    static void deactivate() throws Exception {
        active(false);
    }

    static void active(final boolean value) throws Exception {
        final var field = PluginTiers.class.getDeclaredField("active");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    static void dig(final int frames, final Runnable body) {
        if (frames == 0) {
            body.run();
        } else {
            dig(frames - 1, body);
        }
    }

    /** 在剩下的空間剛好不到 {@code levels} 層的地方執行。只差一點，所以 {@code body} 不會真的用完堆疊。 */
    static void whenShort(final int levels, final Runnable body) {
        if (StackRoom.has(levels, 1)) { // 每次都真的讀，否則編譯後就不再確認
            whenShort(levels, body);
        } else {
            body.run();
        }
    }

    static int deepest() {
        int frames = 256;
        while (true) {
            try {
                dig(frames, () -> {});
                frames += 64;
            } catch (final StackOverflowError expected) {
                return frames;
            }
        }
    }

    /** 在快用完的堆疊上，從每一種深度執行 {@code body}，每次之後都呼叫 {@code check}。@return 有幾次用完了堆疊 */
    static int everyDepth(final Runnable body, final Consumer<String> check) {
        return everyDepth(body, check, LAST_FRAMES, 1);
    }

    /** @param lastFrames 從離底多少層開始，每一層編譯後約 16 位元組 */
    static int everyDepth(final Runnable body, final Consumer<String> check, final int lastFrames, final int step) {
        // 伺服器在外掛第一次被呼叫之前，早就用過這些類別。這裡也先用過一次，不然載入類別會用完堆疊，停在要檢查的步驟中間
        body.run();
        check.accept("暖身");
        int overflows = 0;
        for (int round = 0; round < 4; ++round) { // 編譯之後框架會變小，要重新量
            final int limit = deepest();
            for (int frames = Math.max(0, limit - lastFrames) + round % step; frames <= limit; frames += step) {
                try {
                    dig(frames, body);
                } catch (final StackOverflowError expected) {
                    ++overflows;
                }
                check.accept("第 " + round + " 輪，深度 " + frames + "／" + limit);
            }
        }
        return overflows;
    }

    private static void run(final Supplier<Thread> thread, final CompletableFuture<Void> done) throws Exception {
        final Thread started = thread.get();
        started.start();
        try {
            done.get(150L, TimeUnit.SECONDS);
        } catch (final TimeoutException stuck) {
            final StringBuilder text = new StringBuilder("卡住了：");
            for (final StackTraceElement frame : started.getStackTrace()) {
                text.append("\n  ").append(frame);
            }
            throw new AssertionError(text.toString());
        }
    }

    private static Runnable guarded(final Runnable body, final CompletableFuture<Void> done) {
        return () -> {
            try {
                body.run();
                done.complete(null);
            } catch (final Throwable failure) {
                done.completeExceptionally(failure);
            }
        };
    }

    private static void onSmallStack(final Runnable body) throws Exception {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        run(() -> new Thread(null, guarded(body, done), "StackRoomTest", SMALL_STACK), done);
    }

    static void onTickThread(final Runnable body) throws Exception {
        final CompletableFuture<Void> done = new CompletableFuture<>();
        run(() -> new TickThread(guarded(body, done), "StackRoomTest"), done);
    }

    /** 在區域 A 裡執行。失敗時也要結束區域：權杖沒有還的話，同一個 JVM 裡之後的測試都會一直等。 */
    private static void inRegion(final Runnable body) throws Exception {
        onTickThread(() -> {
            RegionAccess.beginRegion(null, "A");
            Throwable failure = null;
            try {
                body.run();
            } catch (final Throwable thrown) {
                failure = thrown;
                throw thrown;
            } finally {
                try {
                    RegionAccess.releaseBorrowed();
                    RegionAccess.endRegion();
                } catch (final IllegalStateException leaked) {
                    if (failure == null) {
                        throw leaked;
                    }
                    failure.addSuppressed(leaked);
                }
            }
        });
    }

    private static void enterOnce(final PluginGate<String> gate) {
        gate.enter("甲");
        try {
            gate.checkOwned();
        } finally {
            gate.exit();
        }
    }

    @Test
    void 沒有人搶的時候() throws Exception {
        final PluginGate<String> gate = new PluginGate<>(GateConfig.DEFAULT, text -> {});
        onSmallStack(() -> {
            gate.beginRegion("A");
            final int overflows = everyDepth(() -> enterOnce(gate), where -> {
                assertFalse(gate.hasToken(), where);
                enterOnce(gate); // 鎖沒放開的話會停在這裡
            });
            assertTrue(overflows > 0);
            gate.endRegion(); // 少結束一層的話會丟出例外
        });
    }

    @Test
    void 有別人在搶的時候() throws Exception {
        final PluginGate<String> gate = new PluginGate<>(GateConfig.DEFAULT, text -> {});
        final AtomicBoolean stop = new AtomicBoolean();
        final CompletableFuture<Void> other = new CompletableFuture<>();
        final Thread rival = new Thread(null, guarded(() -> {
            for (int i = 0; !stop.get(); ++i) {
                gate.beginRegion("B");
                gate.enter("乙");
                if (i % 3 == 0) {
                    gate.touchForeign("C"); // 停住所有區域
                }
                LockSupport.parkNanos(30_000L);
                gate.exit();
                gate.endRegion();
            }
        }, other), "rival", 0L);
        rival.start();
        try {
            onSmallStack(() -> {
                gate.beginRegion("A");
                final int overflows = everyDepth(() -> {
                    gate.enter("甲");
                    try {
                        gate.touchForeign("D");
                    } finally {
                        gate.exit();
                    }
                    gate.safepoint();
                }, where -> {
                    gate.safepoint(); // 用過獨占時會留到工作單位結束
                    assertFalse(gate.hasToken(), where);
                });
                assertTrue(overflows > 0);
                gate.endRegion();
            });
        } finally {
            stop.set(true);
        }
        other.get(30L, TimeUnit.SECONDS);
    }

    @Test
    void 外掛呼叫一層一層往下時() throws Exception {
        inRegion(() -> {
            final PluginContext context = PluginContext.current();
            final int overflows = everyDepth(new Runnable() {

                private int nested;

                @Override
                public void run() {
                    final PluginCalls.Scope scope = PluginCalls.begin("甲", false);
                    try {
                        if (++this.nested % 40 != 0) {
                            this.run();
                        }
                    } finally {
                        PluginCalls.exit(scope);
                    }
                }
            }, where -> {
                assertEquals(0, context.depth, where);
                assertFalse(PluginCalls.GATE.hasToken(), where);
            });
            assertTrue(overflows > 0);
        });
    }

    @Test
    void 核心替外掛做完一段工作時() throws Exception {
        inRegion(() -> {
            final PluginContext context = PluginContext.current();
            final int overflows = everyDepth(() -> NativeAccess.perform(() -> NativeAccess.perform(() -> null)), where -> {
                assertEquals(0, context.depth, where);
                assertFalse(context.suspended, where);
            });
            assertTrue(overflows > 0);
        });
    }

    @Test
    void 數字溢位之後仍然會輪到真的讀() {
        assertTrue(StackRoom.reads(1), "每條執行緒的第一次");
        for (final int from : new int[] {1, Integer.MAX_VALUE - 40, Integer.MIN_VALUE, -100}) {
            int count = 0;
            for (int i = 0; i < 160; ++i) {
                count += StackRoom.reads(from + i) ? 1 : 0;
            }
            assertEquals(10, count, "從 " + from + " 開始");
        }
    }

    @Test
    void 留下的空間夠用而且平常不會擋下() throws Exception {
        onSmallStack(() -> {
            for (int i = 0; i < 50_000; ++i) {
                StackRoom.ensure(i); // 編譯之後才是平常的樣子
            }
            final int limit = deepest();
            dig(limit * 9 / 10, () -> StackRoom.ensure(1));
            int frames = limit;
            while (true) {
                try {
                    dig(--frames, () -> StackRoom.ensure(2));
                    break;
                } catch (final StackOverflowError expected) {
                    // 再淺一層
                }
            }
            final long left = (limit - frames) * SMALL_STACK / limit;
            assertTrue(left > 6L * 1024L, "只留下 " + left + " 位元組");
        });
    }
}
