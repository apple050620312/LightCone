package lightcone.world;

import com.mojang.logging.LogUtils;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lightcone.config.LightConeConfig;
import org.slf4j.Logger;

/**
 * 在背景寫入玩家的檔案：資料、統計與進度。
 *
 * <p>原版每次都等內容真的寫進硬碟。硬碟忙的時候，正在處理玩家離線或自動存檔的區域會停住，需要所有區域停下來的指令也跟著等。
 * 這裡由區域執行緒準備好獨立的內容，只把寫檔交出去。同一個檔案依交出的順序寫入；讀取之前要先呼叫 {@link #await}，才不會讀到舊的內容。
 */
public final class PlayerWrites {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int THREADS = 2;

    public static final boolean BACKGROUND = LightConeConfig.get().saving.backgroundPlayerData();

    private static final PlayerWrites INSTANCE = new PlayerWrites(BACKGROUND ? pool() : Runnable::run);

    private final ConcurrentHashMap<Path, CompletableFuture<Void>> pending = new ConcurrentHashMap<>();
    private final Executor executor;

    PlayerWrites(final Executor executor) {
        this.executor = executor;
    }

    private static Executor pool() {
        final AtomicInteger count = new AtomicInteger();
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(THREADS, THREADS, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), work -> {
            final Thread thread = new Thread(work, "LightCone Player Data Writer #" + count.getAndIncrement());
            thread.setDaemon(true); // 關閉伺服器時會等全部寫完
            return thread;
        });
        try {
            pool.prestartAllCoreThreads(); // 先建立好而且不收掉：之後系統可能不能再建立執行緒
        } catch (final OutOfMemoryError error) {
            LOGGER.warn("Could not start the threads that write player files", error);
        }
        return orHere(pool);
    }

    /** 交不出去時由目前的執行緒當場執行，內容不可以遺失。 */
    static Executor orHere(final Executor executor) {
        return work -> {
            try {
                executor.execute(work);
            } catch (final OutOfMemoryError | RejectedExecutionException _) { // 系統不能再建立執行緒
                work.run();
            }
        };
    }

    /** {@code write} 要自己處理寫入失敗，也不可以用到之後還會改變的內容。設定關閉時當場寫入。 */
    public static void submit(final Path file, final Runnable write) {
        if (BACKGROUND) {
            INSTANCE.add(file, write);
        } else {
            write.run();
        }
    }

    /** 等這個檔案目前排入的內容都寫完。 */
    public static void await(final Path file) {
        INSTANCE.awaitFile(file);
    }

    /** 這個檔案是否還有內容沒寫完。 */
    public static boolean isWriting(final Path file) {
        return INSTANCE.pending.containsKey(key(file));
    }

    /** 目前排入的內容都寫完時完成。 */
    public static CompletableFuture<Void> written() {
        return CompletableFuture.allOf(INSTANCE.pending.values().toArray(CompletableFuture[]::new));
    }

    /** 等目前排入的內容都寫完。 */
    public static void awaitAll() {
        INSTANCE.awaitEverything();
    }

    void add(final Path file, final Runnable write) {
        final Path key = key(file);
        final CompletableFuture<Void> added = this.pending.compute(key, (_, last) -> {
            final Runnable guarded = () -> {
                try {
                    write.run();
                } catch (final Throwable throwable) { // 後面排入的內容仍要寫入
                    LOGGER.error("Failed to write {}", key, throwable);
                }
            };
            return last == null ? CompletableFuture.runAsync(guarded, this.executor) : last.thenRunAsync(guarded, this.executor);
        });
        added.whenComplete((_, _) -> this.pending.remove(key, added));
    }

    void awaitFile(final Path file) {
        final CompletableFuture<Void> last = this.pending.get(key(file));
        if (last != null) {
            last.join();
        }
    }

    void awaitEverything() {
        for (final CompletableFuture<Void> last : this.pending.values()) {
            last.join();
        }
    }

    boolean isIdle() {
        return this.pending.isEmpty();
    }

    private static Path key(final Path file) {
        return file.toAbsolutePath().normalize();
    }
}
