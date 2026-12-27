package lightcone.region;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 凍結的內容由任何執行緒讀取，解凍則由唯一的主人進行。
 *
 * <p>讀取的人在 {@link #tryRead} 與 {@link #endRead} 之間不可以等待任何東西，所以 {@link #thaw} 只會等很短的時間。
 */
public final class FreezeGate {

    // 0 是使用中；正數是凍結，減 1 是正在讀取的人數；負數是正在解凍，絕對值減 1 是還沒離開的人數
    private final AtomicInteger state = new AtomicInteger();
    private volatile boolean stale;
    private volatile boolean owesSave;

    public boolean isFrozen() {
        return this.state.get() != 0;
    }

    /** 回傳 true 時必須呼叫 {@link #endRead}。 */
    public boolean tryRead() {
        for (;;) {
            final int current = this.state.get();
            if (current <= 0) {
                return false;
            }
            if (this.state.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void endRead() {
        this.state.updateAndGet(current -> current > 0 ? current - 1 : current + 1);
    }

    /** 由主人呼叫，之前的修改在凍結後對所有讀取的人都可見。 */
    public void freeze() {
        if (!this.state.compareAndSet(0, 1)) {
            throw new IllegalStateException("Already frozen");
        }
    }

    /** 由主人呼叫。回來之後不會再有其他執行緒讀取。 */
    public void thaw() {
        final int before = this.state.getAndUpdate(current -> current > 0 ? -current : current);
        if (before <= 0) {
            throw new IllegalStateException("Not frozen");
        }
        while (this.state.get() != -1) {
            Thread.onSpinWait();
        }
        this.stale = false; // 之後由自動存檔或下次凍結之前的存檔處理
        this.state.set(0);
    }

    /**
     * 存檔之後由存檔的人呼叫。
     *
     * <p>原則：打開停放時，每個區塊最後一次寫入硬碟的時間不可以比關閉時早。很多改變不會通知區塊，例如直接改箱子裡的物品堆疊；
     * 沒有停放的話，區塊這時還是沒存檔，之後才會寫入。所以為了凍結而提早做的存檔不算數，凍結期間的存檔也不算。
     * 解凍之後照一般的方式存檔，和關閉時的時機相同，才能清掉。
     *
     * @param toFreeze 只是為了凍結而存檔
     */
    public void saved(final boolean toFreeze) {
        if (toFreeze) {
            this.owesSave = true;
        } else if (!this.isFrozen()) {
            this.owesSave = false;
        }
    }

    /** 最後一次存檔一定要重寫，不管區塊看起來有沒有改過。 */
    public boolean owesSave() {
        return this.owesSave;
    }

    /** 凍結期間還是有人改了內容，硬碟上的是舊的。解凍之後自動清除。任何執行緒都可以呼叫。 */
    public void markStale() {
        this.stale = true;
    }

    public boolean isStale() {
        return this.stale;
    }
}
