package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ParkedClockTest {

    private static final long DUE_IN = 7L;

    /** 停放時還剩 7 個 tick 的排程，喚醒之後還剩幾個。 */
    private static long remaining(final ParkedClock parked, final ParkedClock now) {
        return parked.redstoneTime() + DUE_IN + parked.redstoneOffset(now) - now.redstoneTime();
    }

    @Test
    void sameRegionNeverShifts() {
        final ParkedClock parked = new ParkedClock(1L, 100L, 200L, 1_000L);
        // 區域比世界慢，仍然以區域的時間為準
        final ParkedClock now = new ParkedClock(1L, 103L, 203L, 1_050L);
        assertEquals(0L, parked.redstoneOffset(now));
        assertEquals(0L, parked.tickOffset(now));
        assertEquals(DUE_IN - 3L, remaining(parked, now));
    }

    @Test
    void otherRegionUsesWorldTime() {
        final ParkedClock parked = new ParkedClock(1L, 100L, 200L, 1_000L);
        final ParkedClock now = new ParkedClock(2L, 5_000L, 60L, 1_004L);
        assertEquals(DUE_IN - 4L, remaining(parked, now));
        // 記錄在實體上的 tick 編號：停放時已經過了 10 個 tick 的，現在是 14 個
        assertEquals(14L, now.currentTick() - (parked.currentTick() - 10L + parked.tickOffset(now)));
    }

    @Test
    void worldTimeNeverRunsBackwards() {
        final ParkedClock parked = new ParkedClock(1L, 100L, 200L, 1_000L);
        assertEquals(DUE_IN, remaining(parked, new ParkedClock(2L, 50L, 50L, 999L)));
        assertEquals(100L, parked.redstoneTimeAt(999L));
        assertEquals(130L, parked.redstoneTimeAt(1_030L));
    }
}
