package lightcone.region;

/**
 * 停放之前的存檔失敗時，下一次要隔多久、要不要再記錄。
 *
 * <p>內容有問題的區塊每次都會失敗。一直重試沒有用，只會重複印出同一個錯誤。自動存檔與卸載時的存檔不受影響。
 */
public final class SaveRetry {

    static final long FIRST_NANOS = 10_000_000_000L;
    static final long LONGEST_NANOS = 300_000_000_000L; // 和自動存檔的間隔相同

    private int failures;
    private long next;
    private boolean saving;

    public boolean isDue(final long now) {
        return this.failures == 0 || now - this.next >= 0L;
    }

    public void begin() {
        this.saving = true;
    }

    public void end(final boolean saved, final long now) {
        this.saving = false;
        if (saved) {
            this.failures = 0;
        } else {
            this.next = now + Math.min(LONGEST_NANOS, FIRST_NANOS << Math.min(this.failures, 5));
            ++this.failures;
        }
    }

    /** 現在的存檔是為了停放。 */
    public boolean isSaving() {
        return this.saving;
    }

    /** 上一次停放之前的存檔成功了。 */
    public boolean isSaved() {
        return this.failures == 0;
    }

    /** 現在的錯誤要不要記錄。同一個區塊連續失敗時，為了停放而做的存檔只記錄第一次。 */
    public boolean shouldReport() {
        return !this.saving || this.failures == 0;
    }
}
