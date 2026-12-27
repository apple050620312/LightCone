package lightcone.region;

import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import com.google.common.hash.HashCode;
import java.nio.ByteBuffer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.jspecify.annotations.Nullable;

/**
 * 一個區域檔裡，每個區塊上次寫入的內容摘要。停放會讓同樣的內容反覆存檔，由寫入的執行緒比對，完全相同就不寫。
 *
 * <p>摘要在寫入確定成功之後才記下。之後任何寫入、清除或重建標頭都會先忘掉，失敗時就不會留下。它跟著開啟的檔案，
 * 檔案關閉後重新打開就沒有紀錄，一定會重寫。
 */
public final class SavedContent {

    /**
     * 不比對的欄位。每次存檔都不同，讀取區塊時沒有使用；重建損毀的標頭時用它挑最新的一份，略過相同的內容之後，
     * 最後寫入的那一份仍然最新。
     */
    static final String SAVE_TIME = "LastUpdate";
    private static final int CHUNKS = 32 * 32;

    // 每個區塊兩個 long。摘要剛好是 0 時當成沒有紀錄，只會多寫一次
    private long[] digests;

    /** POI 只有改過才會存檔，不必比對。 */
    public static boolean isEnabled(final RegionFileType type) {
        return IdleChunks.ENABLED && type != RegionFileType.POI_DATA;
    }

    /** @return 不能計算時是 {@code null}，這時照常寫入 */
    public static @Nullable HashCode digest(final CompoundTag content) {
        try {
            return TagDigest.of(content, SAVE_TIME);
        } catch (final RuntimeException ex) {
            return null; // 寫入時會遇到同樣的問題，由那裡回報
        }
    }

    public static boolean isSaved(final RegionFileStorage storage, final int chunkX, final int chunkZ, final @Nullable HashCode digest) {
        final RegionFile file = digest == null ? null : ((ChunkSystemRegionFileStorage)storage).moonrise$getRegionFileIfLoaded(chunkX, chunkZ);
        return file != null && file.lightcone$saved.matches(chunkX, chunkZ, digest);
    }

    /** 寫入成功之後呼叫。 */
    public static void saved(final RegionFileStorage storage, final int chunkX, final int chunkZ, final HashCode digest) {
        final RegionFile file = ((ChunkSystemRegionFileStorage)storage).moonrise$getRegionFileIfLoaded(chunkX, chunkZ);
        if (file != null) {
            file.lightcone$saved.remember(chunkX, chunkZ, digest);
        }
    }

    synchronized boolean matches(final int chunkX, final int chunkZ, final HashCode digest) {
        final int index = index(chunkX, chunkZ);
        final ByteBuffer bytes = ByteBuffer.wrap(digest.asBytes());
        final long first = bytes.getLong(), second = bytes.getLong();
        return this.digests != null && (first | second) != 0L && this.digests[index] == first && this.digests[index + 1] == second;
    }

    synchronized void remember(final int chunkX, final int chunkZ, final HashCode digest) {
        if (this.digests == null) {
            this.digests = new long[CHUNKS * 2];
        }
        final int index = index(chunkX, chunkZ);
        final ByteBuffer bytes = ByteBuffer.wrap(digest.asBytes());
        this.digests[index] = bytes.getLong();
        this.digests[index + 1] = bytes.getLong();
    }

    public synchronized void forget(final int chunkX, final int chunkZ) {
        if (this.digests != null) {
            final int index = index(chunkX, chunkZ);
            this.digests[index] = 0L;
            this.digests[index + 1] = 0L;
        }
    }

    public synchronized void forgetAll() {
        this.digests = null;
    }

    private static int index(final int chunkX, final int chunkZ) {
        return ((chunkZ & 31) << 5 | chunkX & 31) << 1;
    }
}
