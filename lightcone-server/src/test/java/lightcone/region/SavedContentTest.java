package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.patches.chunk_system.storage.ChunkSystemRegionFile;
import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SavedContentTest {

    @TempDir
    Path directory;

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private RegionFileStorage open() {
        return new RegionFileStorage(new RegionStorageInfo("test", Level.OVERWORLD, "chunk"), this.directory, false);
    }

    private static CompoundTag content(final int amount, final long time) {
        final CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", net.minecraft.SharedConstants.getCurrentVersion().dataVersion().version());
        tag.putInt("xPos", 40);
        tag.putInt("zPos", -3);
        tag.putLong("LastUpdate", time);
        tag.putInt("Amount", amount);
        return tag;
    }

    private static void write(final RegionFileStorage storage, final CompoundTag content) throws IOException {
        storage.write(new ChunkPos(40, -3), content);
        SavedContent.saved(storage, 40, -3, SavedContent.digest(content));
    }

    private static boolean isSaved(final RegionFileStorage storage, final CompoundTag content) {
        return SavedContent.isSaved(storage, 40, -3, SavedContent.digest(content));
    }

    @Test
    void onlyTheSaveTimeIsIgnored() {
        assertEquals(SavedContent.digest(content(10, 1L)), SavedContent.digest(content(10, 2L)));
        assertNotEquals(SavedContent.digest(content(10, 1L)), SavedContent.digest(content(3, 1L)));
        final CompoundTag nested = new CompoundTag();
        nested.put("child", content(10, 1L));
        final CompoundTag other = new CompoundTag();
        other.put("child", content(10, 2L));
        assertNotEquals(SavedContent.digest(nested), SavedContent.digest(other)); // 只排除最外層的
        final CompoundTag original = content(10, 1L);
        SavedContent.digest(original);
        assertEquals(content(10, 1L), original);
    }

    @Test
    void sameContentIsSavedOnlyAfterASuccessfulWrite() throws IOException {
        try (RegionFileStorage storage = this.open()) {
            assertFalse(isSaved(storage, content(10, 1L)));
            storage.write(new ChunkPos(40, -3), content(10, 1L)); // 還沒確認成功
            assertFalse(isSaved(storage, content(10, 1L)));
            write(storage, content(10, 1L));
            assertTrue(isSaved(storage, content(10, 5L)));
            assertFalse(isSaved(storage, content(3, 5L)));
            // 同一個檔案的別的區塊、別的檔案
            assertFalse(SavedContent.isSaved(storage, 41, -3, SavedContent.digest(content(10, 1L))));
            assertFalse(SavedContent.isSaved(storage, 40 - 32, -3, SavedContent.digest(content(10, 1L))));
        }
    }

    @Test
    void anythingElseTouchingTheChunkForgetsIt() throws IOException {
        try (RegionFileStorage storage = this.open()) {
            write(storage, content(10, 1L));
            storage.write(new ChunkPos(40, -3), content(3, 2L)); // 失敗或別人的寫入，沒有回報成功
            assertFalse(isSaved(storage, content(10, 1L)));
            assertFalse(isSaved(storage, content(3, 2L)));
            write(storage, content(10, 1L));
            storage.write(new ChunkPos(40, -3), null); // 清除
            assertFalse(isSaved(storage, content(10, 1L)));
            write(storage, content(10, 1L));
            assertTrue(((ChunkSystemRegionFile)storage.moonrise$getRegionFileIfLoaded(40, -3)).moonrise$recalculateHeader());
            assertFalse(isSaved(storage, content(10, 1L)));
        }
    }

    @Test
    void reopenedFilesAreWrittenAgain() throws IOException {
        try (RegionFileStorage storage = this.open()) {
            write(storage, content(10, 1L));
            assertTrue(isSaved(storage, content(10, 1L)));
        }
        try (RegionFileStorage storage = this.open()) {
            assertFalse(isSaved(storage, content(10, 1L))); // 還沒打開
            assertEquals(10, storage.read(new ChunkPos(40, -3)).getIntOr("Amount", 0));
            assertFalse(isSaved(storage, content(10, 1L)));
        }
    }
}
