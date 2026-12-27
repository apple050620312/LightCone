package lightcone.schedule;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 把各區域開始 tick 的時間錯開，每個區域一份。
 *
 * <p>區域大多從同一個區域分出來，沿用同一個預定時間，所以每 50 毫秒就一起執行，互相搶快取、記憶體與時脈，每一個都變慢；
 * 其餘時間核心卻閒著。開始時已經有太多區域在執行的，就把之後的時間往後挪一點，挪到比較空的時段為止，之後間隔照舊。
 */
public final class TickSpacing {

    /** 一次往後挪間隔的幾分之一。20 TPS 時是 0.25 毫秒，正在挪的區域暫時是 19.9 TPS。 */
    static final int STEPS = 200;
    /** 大多數時候都太擠才挪；只是偶爾遇到別的區域執行得比較久時不動。 */
    static final int PATIENCE = 4;

    /** 整台伺服器正在執行的情形。 */
    static final class Load {
        private static final long WINDOW_NANOS = 1_000_000_000L;
        /** 平均要用到兩個核心時，最多允許這麼多倍的區域同時執行；完全沒有餘裕的話永遠排不進去，會一直挪。 */
        private static final double SLACK = 1.25;

        private final AtomicInteger running = new AtomicInteger();
        private final LongAdder busy = new LongAdder();
        private final AtomicLong windowStart;
        /** 這段時間開始時就在執行、還沒有結束的有幾個。結束之前不會算進 {@link #busy}。 */
        private final AtomicInteger unfinished = new AtomicInteger();
        /** 同時執行幾個以內不算擠。 */
        private volatile int comfortable = 1;

        Load(final long now) {
            this.windowStart = new AtomicLong(now);
        }

        int comfortable() {
            return this.comfortable;
        }

        private void finished(final long started, final long now) {
            final int left = this.running.decrementAndGet();
            this.busy.add(now - started);
            final long start = this.windowStart.get();
            if (started - start < 0L) {
                this.unfinished.decrementAndGet();
            }
            if (now - start >= WINDOW_NANOS && this.windowStart.compareAndSet(start, now)) {
                final int stuck = Math.max(0, this.unfinished.getAndSet(left)); // 整段時間都在執行的，挪到哪個時段都會遇到
                this.comfortable = Math.max(1, (int)Math.ceil((this.busy.sumThenReset() / (double)(now - start) + stuck) * SLACK));
            }
        }
    }

    private static final Load SERVER = new Load(System.nanoTime());

    private final Load load;
    /** 只有正在執行這個區域的執行緒使用。 */
    private boolean crowded;
    private int patience = PATIENCE;

    public TickSpacing() {
        this(SERVER);
    }

    TickSpacing(final Load load) {
        this.load = load;
    }

    /** 這個區域開始執行一個 tick。 */
    public void begin() {
        this.crowded = this.load.running.getAndIncrement() >= this.load.comfortable;
    }

    /**
     * 執行完了。每次 {@link #begin} 都要對應一次。
     *
     * @param interval 兩個 tick 的間隔
     * @return 之後的 tick 要往後挪多少
     */
    public long end(final long start, final long now, final long interval) {
        this.load.finished(start, now);
        if (!this.crowded) {
            this.patience = Math.min(PATIENCE, this.patience + 1);
            return 0L;
        }
        this.patience = Math.max(0, this.patience - 1);
        return this.patience == 0 ? interval / STEPS : 0L;
    }
}
