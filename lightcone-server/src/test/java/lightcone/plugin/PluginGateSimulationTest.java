package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** 用隨機情境核對物品守恆、擁有權、停住與死結。大量測試直接執行 {@link #main}。 */
class PluginGateSimulationTest {

    /** 會卡死的版本每個種子都要等逾時，找到幾個就夠了。 */
    private static final int MAX_FAILURES = Integer.getInteger("lightcone.simulation.maxFailures", Integer.MAX_VALUE);

    /** 要不要加入標示支援、卻會在事件途中要求別的區域的外掛。 */
    private static final ThreadLocal<Boolean> NATIVES = ThreadLocal.withInitial(() -> Boolean.getBoolean("lightcone.simulation.natives"));

    /** 標示支援的外掛會不會停下來等別的區域或全域：{@code true}，或 {@code silent} 代表等的時候不告訴協調器。 */
    private static final ThreadLocal<String> WAITS = ThreadLocal.withInitial(() -> System.getProperty("lightcone.simulation.waits", "false"));

    /** 預先要求獨占的人會不會中途放棄。 */
    private static final ThreadLocal<Boolean> QUITTERS = ThreadLocal.withInitial(() -> Boolean.getBoolean("lightcone.simulation.quitters"));

    static final class Totals {
        final Map<String, Integer> failures = new TreeMap<>();
        final Map<String, String> examples = new TreeMap<>();
        int seeds;
        int interrupted;
        int seedsWithHandoff;
        long lateWakes;
        long lent;
        long reused;
        long readsAll;
        long nested;
        long awaited;
        long awaitedKept;
        long quits;
        long waited;
        long answered;
        long yielded;
        long heldWaits;
        long heldYields;
        long quitWaits;
        long blasts;
        long heldLocks;
        long borrowedWaits;
        final long[] refused = new long[4];
        final long[] counts = new long[14];

        void fail(String kind, String detail) {
            failures.merge(kind, 1, Integer::sum);
            examples.putIfAbsent(kind, detail);
        }

        int failed() {
            return failures.values().stream().mapToInt(Integer::intValue).sum();
        }

        @Override
        public String toString() {
            double handlers = Math.max(1, counts[0]) / 1000.0;
            return seeds + " 個種子，核心失敗 " + failed() + " " + failures + "，停下來等 " + waited + "（等到 " + answered + "，讓別人先走 " + yielded + "；借來的區域做到一半時 " + heldWaits + "，讓別人先走 " + heldYields + "，拿不回來 " + quitWaits + "，同時處理兩個地方 " + blasts + "，卡在那裡的鎖而放棄 " + heldLocks + "；獨占是借來的而放棄 " + borrowedWaits + "；碰不到正在等的區域：它等我 " + refused[0] + "、等別人 " + refused[1] + "、要我的權杖 " + refused[2] + "、卡在鎖上 " + refused[3] + "），沿用確認過的答案 " + reused + "，直接讀取整個伺服器 " + readsAll + "，中途借用 " + lent + "（短暫等過 " + awaited + "，等到 " + awaitedKept + "）" + "，外掛狀態被插隊 " + interrupted + "，因為鎖而讓行的種子 "
                + seedsWithHandoff + "，呼叫 " + counts[0] + "／臨時獨占 " + counts[1] + "（其中跟著被碰過的對象 " + counts[6]
                + "，仍有區域不能碰 " + counts[10] + "）／預先獨占 " + counts[2] + "／先取得權杖 " + counts[7] + "／讓醒來的人前進 " + counts[3] + "／鎖循環轉移 "
                + counts[4] + "（可能改到一半 " + counts[8] + "）／讓對方往下走 " + counts[12] + "／等過鎖後照舊寫回 " + counts[13] + "／例外 " + counts[5] + "／核心放棄的操作 " + counts[11] + "，靠期限醒來 " + lateWakes
                + String.format("；每千次呼叫臨時獨占 %.1f 次，其中被碰過 %.1f 次，每次平均等 %.1f µs",
                    counts[1] / handlers, counts[6] / handlers, counts[9] / 1000.0 / Math.max(1, counts[1]));
        }
    }

    static Totals simulate(long from, int seeds, boolean real, boolean locks, int workers, int sections, int ticks) {
        Totals totals = new Totals();
        for (long seed = from; seed < from + seeds && totals.failed() < MAX_FAILURES; seed++) {
            totals.seeds++;
            SimulatedThreads threads = real ? new SimulatedThreads.Real() : new SimulatedThreads.Deterministic(seed);
            GateConfig config = real
                ? new GateConfig(seed % 3 * 5_000, 100_000, seed % 2 == 0 ? 100_000 : 3_000_000, 300_000, 4_000_000_000L, 0)
                : new GateConfig(20_000, 1_000_000, seed % 2 == 0 ? 1_000_000 : 30_000_000, new long[] {3_000, 60_000, 5_000_000}[(int) (seed % 3)], Long.MAX_VALUE / 2, 0);
            SimulatedWorld world = new SimulatedWorld(threads, config, seed, locks, workers, sections, 6, ticks);
            world.natives = NATIVES.get();
            world.quitters = QUITTERS.get();
            world.waits = !WAITS.get().equals("false");
            world.silentWaits = WAITS.get().equals("silent");
            world.forgetsHeld = WAITS.get().equals("forget");
            threads.run();
            long[] counts = new long[14];
            for (GateStats.Snapshot s : world.gate.stats().values()) {
                counts[0] += s.calls();
                counts[1] += s.borrows();
                counts[2] += s.reserves();
                counts[3] += s.advances();
                counts[4] += s.lockHandoffs();
                counts[5] += s.conflicts();
                counts[6] += s.followBorrows();
                counts[7] += s.holds();
                counts[8] += s.halfDone();
                counts[9] += s.borrowWaitNanos();
                counts[10] += s.stuckFollows();
                counts[12] += s.lockPasses();
            }
            counts[11] = world.abandoned.get();
            counts[13] = world.writesAfterLock.get();
            for (int i = 0; i < counts.length; i++) {
                totals.counts[i] += counts[i];
            }
            boolean handoff = counts[3] + counts[4] + counts[12] > 0;
            totals.seedsWithHandoff += handoff ? 1 : 0;
            totals.lent += world.lent.get();
            totals.reused += world.reused.get();
            totals.readsAll += world.readsAll.get();
            totals.nested += world.nestedCalls.get();
            totals.awaited += world.awaited.get();
            totals.awaitedKept += world.awaitedKept.get();
            totals.quits += world.quits.get();
            totals.waited += world.waited.get();
            totals.answered += world.answered.get();
            totals.yielded += world.yielded.get();
            totals.heldWaits += world.heldWaits.get();
            totals.heldYields += world.heldYields.get();
            totals.quitWaits += world.quitWaits.get();
            totals.blasts += world.blasts.get();
            totals.heldLocks += world.heldLocks.get();
            totals.borrowedWaits += world.borrowedWaits.get();
            totals.refused[0] += world.refusedForMe.get();
            totals.refused[1] += world.refusedForOthers.get();
            totals.refused[2] += world.refusedForToken.get();
            totals.refused[3] += world.refusedForLock.get();
            if (threads instanceof SimulatedThreads.Deterministic d) {
                totals.lateWakes += d.lateWakes;
            }
            if (!locks && !world.waits && counts[3] + counts[4] + counts[5] > 0) {
                totals.fail("沒有鎖卻讓行或丟例外", "種子 " + seed + " " + java.util.Arrays.toString(counts));
            }
            String error = threads.failure != null ? threads.failure : world.coreError();
            String plugin = error == null ? world.pluginError() : null;
            if (error != null) {
                int colon = error.indexOf('：');
                totals.fail(colon < 0 ? error.split(" ")[0] : error.substring(0, colon), "種子 " + seed + " " + error);
            } else if (plugin != null) {
                totals.interrupted++;
                if (!handoff) {
                    totals.fail("沒有鎖循環卻被插隊", "種子 " + seed + " " + plugin);
                }
            }
        }
        return totals;
    }

    private static void verify(boolean real, boolean locks, int seeds) {
        Totals totals = simulate(1, seeds, real, locks, 3, 14, 60);
        assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
        if (!real && !locks) {
            assertEquals(0, totals.lateWakes, "沒有鎖時，每次等待都應該由歸還的人喚醒");
        }
        assertTrue(totals.reused > seeds, "幾乎沒有測到：" + totals.reused);
        assertTrue(totals.readsAll > seeds, "幾乎沒有讀取整個伺服器：" + totals.readsAll);
        assertTrue(totals.nested > seeds, "幾乎沒有換到另一個外掛：" + totals.nested);
    }

    private static void verifyNatives(boolean real, boolean locks, int seeds) {
        NATIVES.set(true);
        try {
            Totals totals = simulate(1, seeds, real, locks, 3, 14, 60);
            assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
            assertTrue(totals.lent > seeds, "幾乎沒有測到：" + totals.lent);
            assertTrue(real || totals.awaitedKept > seeds / 20, "幾乎沒有等到：" + totals.awaitedKept + "／" + totals.awaited);
        } finally {
            NATIVES.remove();
        }
    }

    @Test
    void nativePluginsBorrowingInTheMiddleOfAnOperation() {
        verifyNatives(false, false, 300);
    }

    @Test
    void nativePluginsBorrowingWithLocks() {
        verifyNatives(false, true, 500);
    }

    @Test
    void nativePluginsBorrowingOnRealThreads() {
        verifyNatives(true, true, 30);
    }

    private static Totals waiting(String waits, boolean real, boolean locks, int seeds) {
        return waiting(waits, 1L, real, locks, seeds, 3, 14, 60);
    }

    private static Totals waiting(String waits, long from, boolean real, boolean locks, int seeds, int workers, int sections, int ticks) {
        NATIVES.set(true);
        WAITS.set(waits);
        try {
            return simulate(from, seeds, real, locks, workers, sections, ticks);
        } finally {
            NATIVES.remove();
            WAITS.remove();
        }
    }

    private static void verifyWaits(boolean real, boolean locks, int seeds) {
        Totals totals = waiting("true", real, locks, seeds);
        assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
        if (!real && !locks) {
            assertEquals(0, totals.refused[1], "它等的人還能往前走，不可以放棄"); // 真實執行緒下查看的當時可能已經變了
            assertTrue(totals.refused[0] > 0, "沒有測到互相等待");
        }
        assertTrue(totals.yielded > seeds, "幾乎沒有測到：" + totals.yielded + "／" + totals.waited);
        assertTrue(totals.heldYields > seeds / 20, "幾乎沒有在借來的區域做到一半時測到：" + totals.heldYields + "／" + totals.heldWaits);
        assertTrue(totals.answered > totals.waited / 4, "幾乎沒有等到：" + totals.answered + "／" + totals.waited);
    }

    @Test
    void nativePluginsWaitingForOtherRegions() {
        verifyWaits(false, false, 300);
    }

    @Test
    void nativePluginsWaitingWithLocks() {
        verifyWaits(false, true, 500);
    }

    @Test
    void nativePluginsWaitingOnRealThreads() {
        verifyWaits(true, true, 30);
    }

    /** 執行緒和區域多一點，才會有人在別人停下來等的時候一直忙著：等完之後拿不回獨占，而核心還在別的區域做到一半。 */
    @Test
    void nativePluginsLosingTheRightsHalfway() {
        Totals totals = waiting("true", 1L, false, true, 300, 6, 40, 120);
        assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
        assertTrue(totals.quitWaits > 30, "幾乎沒有測到：" + totals.quitWaits + "／" + totals.heldYields);
        assertTrue(totals.blasts > 300, "幾乎沒有同時處理兩個地方：" + totals.blasts);
    }

    /**
     * 要求別的區域時，先讓卡在鎖上的人往前走，之後卻拿不回獨占：先前存取過的區域要繼續停著。這很少發生，6,000 個種子才遇到這兩個，所以固定
     * 跑它們。模擬的步驟改變之後會變成別的情況，要拿掉 {@link PluginGate#touchForeign} 的處理重新找。
     */
    @Test
    void nativePluginsLosingTheRightsAfterSomeoneAdvances() {
        for (long seed : new long[] {50_000_802L, 50_004_375L}) {
            Totals totals = waiting("true", seed, false, true, 1, 6, 40, 120);
            assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
            assertTrue(totals.quitWaits > 0, "沒有測到：種子 " + seed);
        }
    }

    /** 沒有告訴協調器的話，同樣的情境會互相等待。 */
    @Test
    void waitingWithoutTellingTheGateDeadlocks() {
        Totals totals = waiting("silent", false, false, 20);
        assertTrue(totals.failures.getOrDefault("死結", 0) > 10, totals::toString);
    }

    /** 沒有告訴協調器核心在借來的區域做到一半的話，別人會在途中存取那裡。 */
    @Test
    void forgettingTheBorrowedRegionIsNoticed() {
        Totals totals = waiting("forget", false, false, 300);
        assertTrue(totals.failed() > 0, totals::toString);
    }

    @Test
    void givingUpBeforeEveryoneStops() {
        verifyQuitters(false, false, 300);
    }

    @Test
    void givingUpWithLocks() {
        verifyQuitters(false, true, 500);
    }

    @Test
    void givingUpOnRealThreads() {
        verifyQuitters(true, true, 30);
    }

    private static void verifyQuitters(boolean real, boolean locks, int seeds) {
        QUITTERS.set(true);
        try {
            Totals totals = simulate(1, seeds, real, locks, 3, 14, 60);
            assertEquals(0, totals.failed(), () -> totals + "\n" + totals.examples);
            assertTrue(real || totals.quits > seeds, "幾乎沒有測到：" + totals.quits + "／" + totals.counts[2]);
        } finally {
            QUITTERS.remove();
        }
    }

    @Test
    void replayableSchedule() {
        verify(false, false, 300);
    }

    @Test
    void replayableScheduleWithLocks() {
        verify(false, true, 500);
    }

    @Test
    void realThreadsWithLocks() {
        verify(true, true, 30);
    }

    /** 加上 -Dlightcone.simulation.natives=true 時，也有標示支援的外掛在操作中途要求別的區域。參數：起始種子 個數 det|real 有無鎖 tick 執行緒數 section 數 tick 數。 */
    public static void main(String[] args) {
        long start = System.nanoTime();
        Totals totals = simulate(Long.parseLong(args[0]), Integer.parseInt(args[1]), args[2].equals("real"),
            Boolean.parseBoolean(args[3]), Integer.parseInt(args[4]), Integer.parseInt(args[5]), Integer.parseInt(args[6]));
        System.out.printf("%s | %s | %.1f 秒%n", String.join(" ", args), totals, (System.nanoTime() - start) / 1e9);
        totals.examples.forEach((kind, text) ->
            System.out.println("   [" + kind + "] " + text.substring(0, Math.min(text.length(), 3000))));
        System.exit(0);
    }
}
