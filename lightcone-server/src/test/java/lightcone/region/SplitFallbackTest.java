package lightcone.region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import lightcone.config.LightConeConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SplitFallbackTest {

    private static Long2ReferenceOpenHashMap<String> regions() {
        final Long2ReferenceOpenHashMap<String> ret = new Long2ReferenceOpenHashMap<>();
        ret.put(ca.spottedleaf.moonrise.common.util.CoordinateUtils.getChunkKey(1, 0), "右");
        return ret;
    }

    @Test
    void 找不到歸屬時交給其中一個新區域() {
        assertEquals("右", SplitFallback.forChunk(regions(), 4, 16, 0, "測試"));
        assertEquals("右", SplitFallback.forChunk(regions(), 4, 160, 0, "測試"));
        assertEquals("右", SplitFallback.forSection(regions(), 0L, "測試"));
    }

    @Test
    void 關閉時找不到歸屬就丟出例外(@TempDir final Path dir) throws IOException {
        try {
            LightConeConfig.load(Files.writeString(dir.resolve("lightcone.yml"), "crash-protection:\n  misplaced-entities: false\n"));
            assertEquals("右", SplitFallback.forChunk(regions(), 4, 16, 0, "測試"));
            assertThrows(IllegalStateException.class, () -> SplitFallback.forChunk(regions(), 4, 160, 0, "測試"));
            assertThrows(IllegalStateException.class, () -> SplitFallback.forSection(regions(), 0L, "測試"));
        } finally {
            LightConeConfig.load(dir.resolve("defaults.yml"));
        }
    }
}
