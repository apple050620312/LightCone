package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SaveRetryTest {

    private final SaveRetry retry = new SaveRetry();

    private void attempt(final boolean saved, final long now) {
        this.retry.begin();
        this.retry.end(saved, now);
    }

    @Test
    void waitsLongerAfterEachFailure() {
        long now = 5L;
        long wait = SaveRetry.FIRST_NANOS;
        for (int i = 0; i < 40; ++i) {
            assertTrue(this.retry.isDue(now));
            this.attempt(false, now);
            assertFalse(this.retry.isSaved());
            assertFalse(this.retry.isDue(now + wait - 1L));
            now += wait;
            wait = Math.min(SaveRetry.LONGEST_NANOS, wait * 2L);
        }
        assertTrue(this.retry.isDue(now));
    }

    @Test
    void startsOverAfterSuccess() {
        this.attempt(false, 0L);
        this.attempt(true, SaveRetry.FIRST_NANOS);
        assertTrue(this.retry.isSaved());
        assertTrue(this.retry.isDue(SaveRetry.FIRST_NANOS));
    }

    @Test
    void reportsOnlyTheFirstFailureOfTheSameChunk() {
        this.retry.begin();
        assertTrue(this.retry.shouldReport());
        this.retry.end(false, 0L);
        assertTrue(this.retry.shouldReport(), "自動存檔照常記錄");
        this.retry.begin();
        assertFalse(this.retry.shouldReport());
        this.retry.end(true, 0L);
        this.retry.begin();
        assertTrue(this.retry.shouldReport());
    }
}
