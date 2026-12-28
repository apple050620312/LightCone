package lightcone.cpu;

import lightcone.config.LightConeConfig;
import org.jspecify.annotations.Nullable;

/**
 * 一個區域要維持目標 TPS 需要幾顆核心，取最近幾秒的平均。
 *
 * <p>只算區域執行緒實際用掉的 CPU 時間。用經過的時間會把等待 CPU 也算進去，被擠壓的區域會被誤認成更重。
 * 分給輔助執行緒，以及由另外的執行緒在 tick 之間處理的部分不算，因為那些工作不會占用區域執行緒。
 *
 * <p>只有持有這個區域的執行緒可以修改，任何執行緒都可以讀取。
 */
public final class RegionLoad {

    private static final double WINDOW_NANOS = 5.0e9;

    private volatile double cores;
    /** 已經累積多少時間的資料，上限是 {@link #WINDOW_NANOS}。 */
    private double weightNanos;

    /** 只有依負載分配執行緒時需要；關閉時是 {@code null}，不統計。 */
    public static @Nullable RegionLoad create() {
        return LightConeConfig.get().cpu.regionPlacement() ? new RegionLoad() : null;
    }

    /** 1.0 代表剛好用滿一顆核心；超過 1.0 就追不上目標 TPS。還沒有資料時是 0。 */
    public double cores() {
        return this.cores;
    }

    /**
     * 每個 tick 呼叫一次。
     *
     * @param cpuNanos 這個 tick 用掉的 CPU 時間，包括上一個 tick 之後由同一批執行緒處理的工作
     * @param intervalNanos 目標的 tick 間隔；衝刺時沒有間隔，是這個 tick 經過的時間
     */
    public void tick(final long cpuNanos, final long intervalNanos) {
        final double interval = Math.max(1L, intervalNanos);
        final double cpu = Math.max(0L, cpuNanos);
        // 用這個 tick 代表的時間當權重。資料還不夠一個時段時等於一般平均，第一個特別慢的 tick 才不會影響太久
        final double weight = Math.min(WINDOW_NANOS, Math.max(interval, cpu));
        this.weightNanos = Math.min(WINDOW_NANOS, this.weightNanos + weight);
        this.cores += (cpu / interval - this.cores) * (weight / this.weightNanos);
    }

    /** 另一個區域併進來。 */
    public void merge(final RegionLoad other) {
        this.cores += other.cores;
        this.weightNanos = Math.max(this.weightNanos, other.weightNanos);
    }

    /** 從分割前的區域分到 {@code share} 比例的負載。 */
    public void splitFrom(final RegionLoad whole, final double share) {
        this.cores = whole.cores * share;
        // 比例只是估計，所以很快就讓實際量到的取代
        this.weightNanos = whole.weightNanos / 10.0;
    }
}
