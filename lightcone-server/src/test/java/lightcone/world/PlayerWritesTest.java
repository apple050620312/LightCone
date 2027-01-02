package lightcone.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class PlayerWritesTest {

    private static final Path FIRST = Path.of("players", "first.dat");
    private static final Path SECOND = Path.of("players", "second.dat");

    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final PlayerWrites writes = new PlayerWrites(this.executor);

    @AfterEach
    void stop() {
        this.executor.shutdownNow();
    }

    @Test
    void writesOfOneFileKeepTheirOrder() {
        final List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        final List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            final int number = i;
            expected.add(i);
            this.writes.add(FIRST, () -> order.add(number));
        }
        this.writes.awaitFile(FIRST);
        assertEquals(expected, order);
    }

    @Test
    void submittingDoesNotWaitAndOnlyTheSameFileIsAwaited() throws Exception {
        final CountDownLatch disk = new CountDownLatch(1);
        final AtomicInteger written = new AtomicInteger();
        this.writes.add(FIRST, () -> {
            try {
                disk.await();
            } catch (final InterruptedException _) {
                return;
            }
            written.incrementAndGet();
        });
        this.writes.add(SECOND, written::incrementAndGet);
        this.writes.awaitFile(SECOND);
        assertEquals(1, written.get());

        final var reader = this.executor.submit(() -> {
            this.writes.awaitFile(Path.of("players", ".", "first.dat")); // 寫法不同的同一個檔案
            return written.get();
        });
        Thread.sleep(50L);
        assertFalse(reader.isDone());
        disk.countDown();
        assertEquals(2, reader.get(10, TimeUnit.SECONDS));
    }

    @Test
    void failureDoesNotStopLaterWrites() {
        final AtomicInteger written = new AtomicInteger();
        this.writes.add(FIRST, () -> {
            throw new OutOfMemoryError("測試");
        });
        this.writes.add(FIRST, written::incrementAndGet);
        this.writes.awaitEverything();
        assertEquals(1, written.get());
    }

    @Test
    void writesHereWhenNoThreadCanBeStarted() throws Exception {
        final List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch added = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();
        final PlayerWrites writes = new PlayerWrites(PlayerWrites.orHere(work -> {
            if (started.getAndIncrement() > 0) {
                throw new OutOfMemoryError("unable to create native thread");
            }
            this.executor.execute(work);
        }));
        writes.add(FIRST, () -> {
            try {
                added.await();
            } catch (final InterruptedException _) {
                return;
            }
            order.add(1);
        });
        writes.add(FIRST, () -> order.add(2)); // 接在還沒寫完的後面
        added.countDown();
        writes.add(SECOND, () -> order.add(3)); // 前面沒有別的內容
        writes.awaitEverything();
        assertEquals(3, order.size());
        assertTrue(order.indexOf(1) < order.indexOf(2));
        assertForgotten(writes);
    }

    @Test
    void finishedWritesAreForgotten() throws Exception {
        for (int i = 0; i < 500; i++) {
            this.writes.add(Path.of("players", i + ".dat"), () -> {});
        }
        this.writes.awaitEverything();
        assertForgotten(this.writes);
    }

    /** 寫完之後才移除紀錄，兩者之間有很短的空隙。 */
    private static void assertForgotten(final PlayerWrites writes) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!writes.isIdle() && System.nanoTime() < deadline) {
            Thread.sleep(1L);
        }
        assertTrue(writes.isIdle());
    }
}
