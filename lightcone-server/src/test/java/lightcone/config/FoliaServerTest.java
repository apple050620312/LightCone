package lightcone.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 第一次啟動時認出原本使用 Folia 的伺服器：標示支援的外掛是照沒有那些事件的情況寫的。 */
class FoliaServerTest {

    private static final String FOLIA = "_version: 31\nthreaded-regions:\n  threads: -1\n  scheduler: EDF\n";
    private static final String PAPER = "_version: 31\ntimings:\n  enabled: false\n";

    @TempDir
    private Path dir;

    @AfterEach
    void restoreDefaults() {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private Path server(final @Nullable String global, final @Nullable String canvas, final @Nullable String own) throws IOException {
        final Path folder = Files.createTempDirectory(this.dir, "server");
        if (global != null) {
            Files.writeString(folder.resolve("paper-global.yml"), global);
        }
        if (canvas != null) {
            Files.writeString(folder.resolve("canvas-server.yml"), canvas);
        }
        final Path file = folder.resolve("lightcone.yml");
        if (own != null) {
            Files.writeString(file, own);
        }
        LightConeConfig.load(file);
        return file;
    }

    private static boolean events() {
        return LightConeConfig.get().events.nativePlugins();
    }

    private static Object written(final Path file) {
        return YamlConfiguration.loadConfiguration(file.toFile()).get("events.native-plugins");
    }

    @Test
    void 原本使用Folia時不補發事件而且寫進檔案() throws IOException {
        final Path file = this.server(FOLIA, null, null);
        assertFalse(events());
        assertEquals(false, written(file));

        LightConeConfig.load(file); // 第二次啟動照檔案
        assertFalse(events());
        assertEquals(false, written(file));
    }

    @Test
    void 之後可以自己改回來() throws IOException {
        final Path file = this.server(FOLIA, null, null);
        Files.writeString(file, Files.readString(file).replace("native-plugins: false", "native-plugins: true"));
        LightConeConfig.load(file);
        assertTrue(events());
        assertEquals(true, written(file));
    }

    @Test
    void 從Paper換過來或全新的伺服器照常補發() throws IOException {
        assertEquals("auto", written(this.server(PAPER, null, null)));
        assertTrue(events());
        assertEquals("auto", written(this.server(null, null, null)));
        assertTrue(events());
    }

    @Test
    void 已經有自己的設定檔時不再判斷() throws IOException {
        assertEquals("auto", written(this.server(FOLIA, null, "regions:\n  early-split: true\n"))); // 這個核心自己也會寫入 threaded-regions
        assertTrue(events());
    }

    @Test
    void 執行過之後刪掉設定檔重新產生時不會認錯() throws IOException {
        final Path file = this.server(null, null, null); // 全新的伺服器
        Files.writeString(file.resolveSibling("paper-global.yml"), FOLIA); // 這個核心接著會寫入
        Files.delete(file);
        LightConeConfig.load(file);
        assertEquals("auto", written(file));
        assertTrue(events());
    }

    @Test
    void 原本使用Folia的伺服器刪掉設定檔重新產生時結果相同() throws IOException {
        final Path file = this.server(FOLIA, null, null);
        for (int i = 0; i < 2; ++i) {
            Files.delete(file);
            LightConeConfig.load(file);
            assertFalse(events());
            assertEquals(false, written(file));
        }
    }

    @Test
    void 設定檔寫不進去時下次啟動還會再判斷() throws IOException {
        final Path file = this.server(FOLIA, null, null);
        final Path folder = Files.createTempDirectory(this.dir, "server");
        Files.copy(file.resolveSibling("paper-global.yml"), folder.resolve("paper-global.yml"));
        LightConeConfig.load(folder.resolve("a".repeat(300) + ".yml")); // 檔名太長
        assertFalse(events());
        try (final Stream<Path> files = Files.list(folder)) {
            assertEquals(List.of("paper-global.yml"), files.map(path -> path.getFileName().toString()).toList());
        }
    }

    @Test
    void 原本就有設定檔的伺服器也會留下記號() throws IOException {
        final Path file = this.server(FOLIA, null, "regions:\n  early-split: true\n"); // 從沒有記號的版本更新
        Files.delete(file);
        LightConeConfig.load(file);
        assertEquals("auto", written(file));
    }

    @Test
    void 從CanvasMC換過來時照原本的方式判斷() throws IOException {
        assertEquals("auto", written(this.server(FOLIA, "server-mod-name: x\n", null)));
        assertFalse(events());
    }

    @Test
    void 全域設定檔壞掉時當作不知道() throws IOException {
        assertEquals("auto", written(this.server("threaded-regions: [\n  a: b", null, null)));
        assertTrue(events());
    }
}
