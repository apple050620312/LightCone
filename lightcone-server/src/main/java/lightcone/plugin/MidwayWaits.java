package lightcone.plugin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * 操作做到一半才等權杖、又等不到的外掛，一段時間內不再等，照沒有等待時的方式處理。權杖一直被占用時，這種等待每次都是白費，而且
 * 每次執行區域都可能重來。第一次停 {@link #FIRST_NANOS}，連續等不到就加倍，最多 {@link #MOST_NANOS}；等到一次，或停完之後隔了
 * {@link #APART_NANOS} 才又等不到，就重新算起。
 */
final class MidwayWaits {

    static final long FIRST_NANOS = TimeUnit.SECONDS.toNanos(1L);
    static final long MOST_NANOS = TimeUnit.MINUTES.toNanos(1L);
    static final long APART_NANOS = TimeUnit.MINUTES.toNanos(1L);

    /** 記不住的入口，例如載入區塊的回呼與選單：永遠是做到一半才等。 */
    static final MidwayWaits UNKNOWN = new MidwayWaits();
    /**
     * 記得住的入口。第一次一定是做到一半才等，不算；已經記住還是等到這裡，才是先取得權杖對它沒有用，例如沒有動作會先取得權杖的
     * 事件，或外掛用 API 執行的指令。
     */
    static final MidwayWaits KNOWN = new MidwayWaits();

    private record Rest(long until, long nanos) {}

    private final Map<String, Rest> plugins = new ConcurrentHashMap<>();

    private MidwayWaits() {}

    boolean isResting(final String plugin) {
        final Rest rest = this.plugins.get(plugin);
        return rest != null && Entrance.clock.getAsLong() - rest.until < 0L;
    }

    /** @param start 開始等的時間。幾個區域同時等不到只算一次 */
    void missed(final String plugin, final long start) {
        this.plugins.compute(plugin, (name, last) -> {
            if (last != null && start - last.until < 0L) {
                return last;
            }
            final boolean again = last != null && start - last.until < APART_NANOS;
            final long nanos = again ? Math.min(last.nanos * 2L, MOST_NANOS) : FIRST_NANOS;
            return new Rest(Entrance.clock.getAsLong() + nanos, nanos);
        });
    }

    void reached(final String plugin) {
        this.plugins.remove(plugin);
    }

    /** 外掛停用之後呼叫。 */
    static void forgetAll(final String plugin) {
        UNKNOWN.reached(plugin);
        KNOWN.reached(plugin);
    }

    /** 記得住的入口等不到之後，入口結束時呼叫：這次才記住的，下次會先取得權杖，不必停。 */
    static void forgive(final PluginContext context, final @Nullable Entrance entrance) {
        if (context.missed != null && entrance != null && entrance.rememberedSince(context.missedAt)) {
            context.missed = null;
        }
    }

    /** 工作單位結束時呼叫，{@link PluginContext#missed} 還留著就是沒有入口會因此改變。 */
    static void settle(final PluginContext context) {
        KNOWN.missed(context.missed, context.missedAt);
        context.missed = null;
    }
}
