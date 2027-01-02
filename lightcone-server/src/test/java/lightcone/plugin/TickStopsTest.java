package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class TickStopsTest {

    @Test
    void waitsAreSharedByRunTime() {
        final TickStops.Ledger ledger = new TickStops.Ledger();
        ledger.ran("第一個", 1L);
        ledger.ran("很慢的", 79L);
        final Map<String, Long> shares = ledger.shares(1_000L, 20L);
        // 剩下的 200 是等大家停下來的時間，不算在任何外掛身上
        assertEquals(Map.of("第一個", 10L, "很慢的", 790L), shares);
        ledger.settle(1_000L, 20L);
        assertEquals(shares, ledger.shares(1_000L, 20L));
    }

    @Test
    void timeSpentWhileNobodyWaitedIsNotCharged() {
        final TickStops.Ledger ledger = new TickStops.Ledger();
        ledger.ran("開機時很慢的", 10_000L);
        ledger.settle(0L, 0L);
        ledger.ran("現在很慢的", 50L);
        ledger.settle(500L, 0L);
        assertEquals(Map.of("現在很慢的", 500L), ledger.shares(500L, 0L));
    }

    @Test
    void nothingToShareBeforeTheFirstStop() {
        assertTrue(new TickStops.Ledger().shares(5L, 0L).isEmpty());
        assertTrue(TickStops.shares(Map.of()).isEmpty());
    }
}
