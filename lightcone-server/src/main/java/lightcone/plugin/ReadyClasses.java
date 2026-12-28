package lightcone.plugin;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import lightcone.config.LightConeConfig;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.event.Event;
import org.slf4j.Logger;

/**
 * 啟動時先初始化之後才會用到的類別。
 *
 * <p>類別第一次用到時才初始化。那時堆疊正好用完的話，初始化會失敗，而且之後永遠不能再用。外掛無限呼叫自己時就會這樣，先遇到的是
 * 還沒有用過的事件，以及通知「外掛出錯了」的事件。少了後者，之後任何生物出錯都會變成整個區域出錯，整台伺服器就停止了；少了植物生長
 * 這類事件時也一樣。
 *
 * <p>只處理自己的類別、事件，與建立事件要用的。其他類別也有相同的問題，但多半在外掛載入期間就用過了。
 */
public final class ReadyClasses {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String SUFFIX = ".class";

    /** 包括底下的資料夾。 */
    private static final List<String> FOLDERS = List.of(
        ReadyClasses.class.getPackageName().split("\\.", 2)[0] + "/",
        "com/destroystokyo/paper/event/", "com/destroystokyo/paper/exception/", "io/canvasmc/canvas/event/", "io/papermc/paper/event/",
        "io/papermc/paper/threadedregions/scheduler/", "org/bukkit/event/"
    );
    /** 產生監聽器時用的範本，不會直接使用，也不能直接初始化。 */
    private static final String TEMPLATES = "io/papermc/paper/event/executor/";
    /** 建立方塊與物品的事件時要用的。 */
    private static final List<Class<?>> BUILDERS = List.of(CraftBlockData.class, CraftBlockStates.class, CraftItemStack.class);

    private ReadyClasses() {}

    /** 載入外掛之前呼叫，設定與登錄表要先準備好。 */
    public static void prepare() {
        if (!LightConeConfig.get().crashProtection.prepareClasses()) {
            return;
        }
        try {
            find().forEach(ReadyClasses::initialize);
            BUILDERS.forEach(type -> initialize(type.getName()));
        } catch (final IOException | URISyntaxException ex) {
            LOGGER.warn("沒有先準備好伺服器的類別，外掛無限呼叫自己時可能讓伺服器停止", ex);
        }
    }

    /** @return 是否成功；失敗的類別就算等到要用時再初始化，結果也相同 */
    static boolean initialize(final String name) {
        try {
            Class.forName(name, true, ReadyClasses.class.getClassLoader());
            return true;
        } catch (final Exception | LinkageError ex) {
            LOGGER.debug("Cannot prepare {}", name, ex);
            return false;
        }
    }

    /** {@link #FOLDERS} 裡的類別名稱，包括巢狀的。API 與伺服器在不同的 jar。 */
    static Set<String> find() throws IOException, URISyntaxException {
        final Set<String> names = new TreeSet<>();
        for (final Class<?> type : List.of(Event.class, ReadyClasses.class)) {
            final CodeSource source = type.getProtectionDomain().getCodeSource();
            if (source == null) {
                throw new IOException("Unknown location of " + type.getName());
            }
            final Path location = Path.of(source.getLocation().toURI());
            if (Files.isDirectory(location)) {
                for (final String folder : FOLDERS) {
                    if (Files.isDirectory(location.resolve(folder))) {
                        try (Stream<Path> files = Files.walk(location.resolve(folder))) {
                            files.forEach(file -> add(names, location.relativize(file).toString().replace('\\', '/')));
                        }
                    }
                }
            } else {
                try (JarFile jar = new JarFile(location.toFile())) {
                    jar.stream().map(ZipEntry::getName).filter(name -> FOLDERS.stream().anyMatch(name::startsWith)).forEach(name -> add(names, name));
                }
            }
        }
        return names;
    }

    private static void add(final Set<String> names, final String file) {
        if (file.endsWith(SUFFIX) && !file.startsWith(TEMPLATES)) {
            names.add(file.substring(0, file.length() - SUFFIX.length()).replace('/', '.'));
        }
    }
}
