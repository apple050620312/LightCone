package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class FreezeGateTest {

    @Test
    void earlySaveNeverReplacesTheLastOne() {
        final FreezeGate gate = new FreezeGate();
        assertFalse(gate.owesSave());
        gate.saved(true); // 停放之前
        gate.freeze();
        assertTrue(gate.owesSave());
        gate.saved(false); // 停放期間的自動存檔或全部存檔
        assertTrue(gate.owesSave());
        gate.thaw();
        assertTrue(gate.owesSave()); // 回到區域後還沒存過
        gate.freeze(); // 內容看起來沒變，沒有再存就停放
        gate.thaw();
        assertTrue(gate.owesSave());
        gate.saved(false); // 回到區域後的一般存檔，關閉停放時也是這時候寫入
        assertFalse(gate.owesSave());
        gate.freeze();
        assertFalse(gate.owesSave());
    }

    @Test
    void onlyFrozenContentCanBeRead() {
        final FreezeGate gate = new FreezeGate();
        assertFalse(gate.tryRead());
        gate.freeze();
        assertTrue(gate.tryRead());
        assertTrue(gate.tryRead());
        gate.endRead();
        gate.endRead();
        gate.thaw();
        assertFalse(gate.isFrozen());
        assertFalse(gate.tryRead());
        assertThrows(IllegalStateException.class, gate::thaw);
    }

    @Test
    void thawingWaitsForReadersAndRefusesNewOnes() throws InterruptedException {
        final FreezeGate gate = new FreezeGate();
        gate.freeze();
        assertTrue(gate.tryRead());
        final Thread owner = new Thread(gate::thaw);
        owner.start();
        while (gate.tryRead()) {
            gate.endRead();
        }
        assertTrue(owner.isAlive());
        gate.endRead();
        owner.join();
        assertFalse(gate.isFrozen());
    }

    @Test
    void readersNeverSeeAChangeInProgress() throws InterruptedException {
        final FreezeGate gate = new FreezeGate();
        final int[] content = new int[64]; // 故意不同步，只靠這個類別保護
        final AtomicInteger torn = new AtomicInteger();
        final AtomicInteger reads = new AtomicInteger();
        final Thread[] readers = new Thread[3];
        for (int i = 0; i < readers.length; ++i) {
            readers[i] = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    if (gate.tryRead()) {
                        final int first = content[0];
                        for (final int value : content) {
                            if (value != first) {
                                torn.incrementAndGet();
                            }
                        }
                        gate.endRead();
                        reads.incrementAndGet();
                    }
                }
            });
            readers[i].start();
        }
        for (int round = 1; round <= 20_000 || reads.get() < 1_000; ++round) {
            for (int i = 0; i < content.length; ++i) {
                content[i] = round;
            }
            gate.freeze();
            Thread.onSpinWait();
            gate.thaw();
        }
        for (final Thread reader : readers) {
            reader.interrupt();
            reader.join();
        }
        assertEquals(0, torn.get());
    }

    @Test
    void staleContentIsRememberedUntilThawed() {
        final FreezeGate gate = new FreezeGate();
        gate.freeze();
        assertFalse(gate.isStale());
        gate.markStale();
        assertTrue(gate.isStale());
        assertTrue(gate.isFrozen(), "只是記下來，不會解凍");
        gate.thaw();
        assertFalse(gate.isStale());
    }
}
