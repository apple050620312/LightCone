package lightcone.cpu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;
import lightcone.config.LightConeConfig;

/**
 * 執行區域的執行緒用掉多少 CPU 時間，以及想執行卻等不到 CPU 多久。
 *
 * <p>資料來自 Linux 每條執行緒的 {@code schedstat}，只在查詢時讀取。其他系統沒有登記任何執行緒，查詢結果是空的。
 */
public final class ThreadTimes {

    public enum Kind {
        /** 執行區域。 */
        REGION,
        /** 區域內平行的輔助執行緒。 */
        HELPER,
        /** 在兩個 tick 之間處理區域的工作。 */
        TASKS
    }

    /**
     * 執行緒啟動以來的累計值。
     *
     * @param runNanos 在 CPU 上執行的時間
     * @param waitNanos 已經可以執行、還在排隊等 CPU 的時間。休眠與等鎖不算
     */
    public record Times(long runNanos, long waitNanos) {}

    /**
     * 一段期間內某一種執行緒的合計。
     *
     * @param cores 平均用掉幾個邏輯處理器
     * @param waiting 平均有幾條執行緒想執行卻在等 CPU。每次喚醒都會等一下子，所以很閒時也不是 0
     */
    public record Usage(int threads, double cores, double waiting) {}

    /** @param index 同一種執行緒裡的第幾條，由 0 開始 */
    public record Tracked(Kind kind, int index) {}

    /** 鍵是作業系統的執行緒編號，不是 {@link Thread#threadId()}。 */
    private static final Map<Long, Tracked> THREADS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Tracked> CURRENT = new ThreadLocal<>();
    private static final long MIN_INTERVAL_NANOS = 1_000_000_000L;
    private static final Sampler COMMAND = new Sampler(System.nanoTime());
    private static long lastQuery = System.nanoTime() - MIN_INTERVAL_NANOS;
    private static Map<Kind, Usage> lastResult = Map.of();

    private ThreadTimes() {}

    /** 執行 {@code body}，期間計入 {@code kind}。由要計入的執行緒自己呼叫；已經登記過的改用新的種類。沒有功能需要時只執行。 */
    public static void track(final Kind kind, final int index, final Runnable body) {
        if (LightConeConfig.get().cpu.measuresThreads()) {
            register(kind, index, body);
        } else {
            body.run();
        }
    }

    static void register(final Kind kind, final int index, final Runnable body) {
        final Tracked tracked = new Tracked(kind, index);
        CURRENT.set(tracked);
        final long thread = currentThread();
        if (thread != -1L) {
            THREADS.put(thread, tracked);
        }
        try {
            body.run();
        } finally {
            if (thread != -1L) {
                THREADS.remove(thread);
            }
            CURRENT.remove();
        }
    }

    /** 上次查詢到現在的使用量；第一次是啟動到現在。間隔不到一秒時回傳上次的結果。 */
    public static synchronized Map<Kind, Usage> sinceLastQuery() {
        final long now = System.nanoTime();
        if (now - lastQuery >= MIN_INTERVAL_NANOS) {
            lastQuery = now;
            lastResult = COMMAND.sample(now, THREADS, ThreadTimes::read);
        }
        return lastResult;
    }

    /** 目前的執行緒；沒有登記時是 {@code null}。 */
    static Tracked current() {
        return CURRENT.get();
    }

    /**
     * 可以綁定的執行緒。
     *
     * <p>處理 tick 之間工作的執行緒不綁：同一條會輪流處理所有區域，沒有哪一組 L3 比較適合；不綁才能用當時閒著的核心，
     * 不和固定在核心上的區域執行緒搶。它們可能由已經綁定的執行緒建立，不列在這裡，繼承到的範圍才會還原。
     */
    static Map<Long, Tracked> bindable() {
        return bindable(THREADS);
    }

    static Map<Long, Tracked> bindable(final Map<Long, Tracked> threads) {
        final Map<Long, Tracked> ret = new HashMap<>(threads);
        ret.values().removeIf(tracked -> tracked.kind == Kind.TASKS);
        return ret;
    }

    private static long currentThread() {
        try {
            // 內容是「程序編號/task/執行緒編號」
            return Long.parseLong(Files.readSymbolicLink(Path.of("/proc/thread-self")).getFileName().toString());
        } catch (final IOException | RuntimeException ex) {
            return -1L; // 不是 Linux，或環境不讓我們讀；少了統計不影響執行
        }
    }

    static Times read(final long thread) {
        try {
            return parse(Files.readString(Path.of("/proc/self/task/" + thread + "/schedstat")));
        } catch (final IOException ex) {
            return null; // 剛好結束
        }
    }

    /** 內容是三個數字：執行時間、等待時間（奈秒）與換上 CPU 的次數。看不懂時回傳 {@code null}。 */
    static Times parse(final String schedstat) {
        final String[] parts = schedstat.strip().split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        try {
            return new Times(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (final NumberFormatException ex) {
            return null;
        }
    }

    /** 記住上次的累計值，算出兩次之間的使用量。不可以同時由多條執行緒使用。 */
    static final class Sampler {

        private Map<Long, Times> previous = Map.of();
        private long previousNanos;

        Sampler(final long now) {
            this.previousNanos = now;
        }

        Map<Kind, Usage> sample(final long now, final Map<Long, Tracked> threads, final LongFunction<Times> reader) {
            final double elapsed = Math.max(1L, now - this.previousNanos);
            final Map<Long, Times> current = new HashMap<>();
            final Map<Kind, long[]> totals = new EnumMap<>(Kind.class);
            threads.forEach((thread, tracked) -> {
                final Times times = reader.apply(thread);
                if (times == null) {
                    return;
                }
                current.put(thread, times);
                Times before = this.previous.get(thread);
                if (before == null || before.runNanos > times.runNanos || before.waitNanos > times.waitNanos) {
                    before = new Times(0L, 0L); // 新的執行緒，或編號被重複使用
                }
                final long[] total = totals.computeIfAbsent(tracked.kind, key -> new long[3]);
                ++total[0];
                total[1] += times.runNanos - before.runNanos;
                total[2] += times.waitNanos - before.waitNanos;
            });
            this.previous = current;
            this.previousNanos = now;
            final Map<Kind, Usage> ret = new EnumMap<>(Kind.class);
            totals.forEach((kind, total) -> ret.put(kind,
                new Usage((int)total[0], total[1] / elapsed, total[2] / elapsed)));
            return ret;
        }
    }
}
