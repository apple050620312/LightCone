package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import lightcone.config.LightConeConfig;
import lightcone.config.TestWorlds;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.block.BlockFace;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.entity.HandleProbe;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 排隊的外掛在自己的執行緒上可以略過哪些擁有權檢查。 */
public class AsyncReadsTest {

    /** 由外掛的載入器重新載入，堆疊上才是外掛的類別。 */
    public static final class GetsHandle implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.getHandle();
        }
    }

    /** 取得實體的方法檢查擁有權時問的。 */
    public static final class EntersEntity implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return AsyncReads.isAllowed("Accessing entity state off owning region's thread");
        }
    }

    public static final class SetsHealth implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.setHealth();
        }
    }

    public static final class Teleports implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.teleport();
        }
    }

    public static final class Kicks implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.kick();
        }
    }

    /** 呼叫真正的方塊 API。世界是空殼，通過檢查之後才會因為缺少內容而失敗。 */
    private static boolean passes(final Runnable read) {
        try {
            read.run();
        } catch (final RuntimeException ex) {
            // 空殼的世界沒有名稱，被拒絕時在組出錯誤訊息的途中就會失敗
            return Arrays.stream(ex.getStackTrace()).noneMatch(frame -> frame.getClassName().equals(TickThread.class.getName()));
        }
        return true;
    }

    public static boolean read(final int method) {
        final CraftBlock block = CraftBlock.at(TestWorlds.world(), BlockPos.ZERO);
        return passes(switch (method) {
            case 0 -> block::getBlockState;
            case 1 -> block::getBiome;
            case 2 -> block::getComputedBiome;
            case 3 -> () -> block.setBiome(null);
            case 4 -> () -> block.getBlockPower(BlockFace.SELF);
            case 5 -> () -> block.isBlockFaceIndirectlyPowered(BlockFace.UP);
            case 6 -> () -> block.canPlace(null);
            default -> throw new IllegalArgumentException();
        });
    }

    public static final class ReadsBlock implements IntFunction<Callable<Boolean>> {
        @Override
        public Callable<Boolean> apply(final int method) {
            return () -> read(method);
        }
    }

    public static final class SeesPlayer implements Predicate<ServerPlayer> {
        @Override
        public boolean test(final ServerPlayer player) {
            return AsyncReads.isTravelling(player);
        }
    }

    /** 執行時堆疊上沒有外掛自己的方法，只有方法參照產生的類別。 */
    public static final class PassesMethodReference implements Supplier<Callable<Boolean>> {
        @Override
        public Callable<Boolean> get() {
            return HandleProbe::getHandle;
        }
    }

    /** 只把封包送給玩家，不改世界。 */
    public static final class SendsPackets implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.sendEquipmentChange() && HandleProbe.sendPotionEffectChange() && HandleProbe.sendPotionEffectChangeRemove()
                && HandleProbe.sendEntityEffect() && HandleProbe.sendBlockDamage() && HandleProbe.playHurtAnimation() && HandleProbe.playEffect();
        }
    }

    /** 送封包之外還會改實體的揮手狀態。Paper 也不檢查。 */
    public static final class SwingsHand implements Callable<Boolean> {
        @Override
        public Boolean call() {
            return HandleProbe.swingMainHand();
        }
    }

    private static final class PluginLoader extends ClassLoader implements ConfiguredPluginClassLoader {
        private final PluginMeta meta;

        PluginLoader(final String name) {
            super(AsyncReadsTest.class.getClassLoader());
            this.meta = new PluginDescriptionFile(name, "1", "example.Main");
        }

        @SuppressWarnings("unchecked")
        <T> T load(final Class<?> type) throws Exception {
            try (InputStream in = AsyncReadsTest.class.getResourceAsStream("AsyncReadsTest$" + type.getSimpleName() + ".class")) {
                final byte[] code = in.readAllBytes();
                return (T)this.defineClass(type.getName(), code, 0, code.length).getDeclaredConstructor().newInstance();
            }
        }

        @Override
        public PluginMeta getConfiguration() {
            return this.meta;
        }

        @Override
        public Class<?> loadClass(final String name, final boolean resolve, final boolean checkGlobal, final boolean checkLibraries) throws ClassNotFoundException {
            return this.loadClass(name, resolve);
        }

        @Override
        public void init(final JavaPlugin plugin) {}

        @Override
        public JavaPlugin getPlugin() {
            return null;
        }

        @Override
        public PluginClassLoaderGroup getGroup() {
            return null;
        }

        @Override
        public void close() {}
    }

    @TempDir
    private Path dir;
    private boolean active;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> queued() throws Exception {
        return (Set<String>)field("QUEUED").get(null);
    }

    private static Field field(final String name) throws Exception {
        final Field field = PluginTiers.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @BeforeEach
    void start() throws Exception {
        this.active = field("active").getBoolean(null);
        field("active").setBoolean(null, true);
        queued().add("AsyncQueued");
    }

    @AfterEach
    void stop() throws Exception {
        queued().remove("AsyncQueued");
        field("active").setBoolean(null, this.active);
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private static boolean onOwnThread(final Callable<Boolean> call) throws Exception {
        final FutureTask<Boolean> task = new FutureTask<>(call);
        new Thread(task, "plugin network").start();
        return task.get();
    }

    private static boolean onRegionThread(final Callable<Boolean> call) throws Exception {
        final FutureTask<Boolean> task = new FutureTask<>(call);
        new TickThread(task, "region").start();
        return task.get();
    }

    @Test
    void queuedPluginGetsHandleOnItsOwnThread() throws Exception {
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").load(GetsHandle.class)));
    }

    /** 每個方法都用新的執行緒：確認過一次之後會直接放行一陣子，看不出是哪一個方法被擋下。 */
    @Test
    void queuedPluginReadsBlocksOnItsOwnThread() throws Exception {
        final IntFunction<Callable<Boolean>> queued = new PluginLoader("AsyncQueued").load(ReadsBlock.class);
        final IntFunction<Callable<Boolean>> supported = new PluginLoader("AsyncNative").load(ReadsBlock.class);
        for (int method = 0; method < 7; ++method) {
            assertFalse(onOwnThread(supported.apply(method)), "標示支援的外掛，方法 " + method);
            assertTrue(onOwnThread(queued.apply(method)), "排隊的外掛，方法 " + method);
        }
    }

    /** 區域執行緒碰到別的區域的實體時要取得獨占，不可以在這裡放行。 */
    @Test
    void regionThreadNeverSkipsTheCheck() throws Exception {
        assertFalse(onRegionThread(new PluginLoader("AsyncQueued").load(GetsHandle.class)));
    }

    @Test
    void pluginThatSupportsRegionsIsStillChecked() throws Exception {
        assertFalse(onOwnThread(new PluginLoader("AsyncNative").load(GetsHandle.class)));
        assertFalse(onOwnThread(new GetsHandle()));
    }

    /** Paper 不檢查這些寫入。 */
    @Test
    void queuedPluginWritesToTheEntity() throws Exception {
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").load(SetsHealth.class)));
        assertFalse(onOwnThread(new PluginLoader("AsyncNative").load(SetsHealth.class)));
    }

    /** 傳送與移除實體等檢查沒有列出來，不可以因為外掛排隊就放行。 */
    @Test
    void checksThatAreNotListedStillFail() throws Exception {
        assertFalse(onOwnThread(new PluginLoader("AsyncQueued").load(Teleports.class)));
    }

    @Test
    void methodReferenceRunByAnotherThreadBelongsToThePlugin() throws Exception {
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").<Supplier<Callable<Boolean>>>load(PassesMethodReference.class).get()));
        assertFalse(onOwnThread(new PluginLoader("AsyncNative").<Supplier<Callable<Boolean>>>load(PassesMethodReference.class).get()));
    }

    /** 確認過之後的幾次不再走訪堆疊，用完要重新確認。執行緒池換成別的外掛的工作時，最多多放行這幾次。 */
    @Test
    void confirmedThreadIsCheckedAgainAfterAWhile() throws Exception {
        final Callable<Boolean> queued = new PluginLoader("AsyncQueued").load(GetsHandle.class);
        final Callable<Boolean> supported = new PluginLoader("AsyncNative").load(GetsHandle.class);
        assertTrue(onOwnThread(() -> {
            assertFalse(AsyncReads.isConfirmed());
            assertTrue(queued.call());
            assertFalse(supported.call()); // 每次都看是哪個方法要求檢查的入口，不受影響
            for (int left = AsyncReads.TRUSTED_CALLS; left > 0; --left) {
                assertTrue(AsyncReads.isConfirmed());
            }
            assertFalse(AsyncReads.isConfirmed());
            return queued.call() && AsyncReads.isConfirmed();
        }));
    }

    /** 取得實體之後什麼都能做，所以每次都確認呼叫者：執行緒剛執行過排隊的外掛，也不可以放行接著執行的其他外掛。 */
    @Test
    void confirmedThreadStillChecksWhoGetsTheEntity() throws Exception {
        final Callable<Boolean> queued = new PluginLoader("AsyncQueued").load(EntersEntity.class);
        final Callable<Boolean> blocks = new PluginLoader("AsyncQueued").load(GetsHandle.class);
        final Callable<Boolean> supported = new PluginLoader("AsyncNative").load(EntersEntity.class);
        assertTrue(onOwnThread(() -> {
            assertTrue(blocks.call());
            assertFalse(supported.call());
            assertTrue(queued.call());
            assertFalse(supported.call());
            return AsyncReads.isConfirmed(); // 方塊與世界的讀寫仍然只確認一次
        }));
    }

    /** 拒絕操作時每次都確認呼叫者，同一條執行緒上伺服器自己的工作不可以被當成外掛的。 */
    @Test
    void confirmedThreadDoesNotRefuseWorkOfTheServer() throws Exception {
        final Callable<Boolean> queued = new PluginLoader("AsyncQueued").load(GetsHandle.class);
        assertTrue(onOwnThread(() -> queued.call() && new Kicks().call()));
        assertFalse(onOwnThread(() -> queued.call() && AsyncReads.isQueuedCaller()));
        assertFalse(onRegionThread(() -> queued.call() || AsyncReads.isConfirmed()));
    }

    @Test
    void everythingIsRefusedWhenTurnedOff() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("off.yml"), "plugins:\n  async-access: false\n"));
        assertFalse(onOwnThread(new PluginLoader("AsyncQueued").load(GetsHandle.class)));
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").load(Kicks.class)));
    }

    /** Paper 不允許在背景踢出玩家；標示支援的外掛照 Folia 的規則可以。 */
    @Test
    void operationsPaperRefusesAreRefusedForQueuedPlugins() throws Exception {
        final Callable<Boolean> queued = new PluginLoader("AsyncQueued").load(Kicks.class);
        assertThrows(ExecutionException.class, () -> onOwnThread(queued));
        assertTrue(onRegionThread(queued));
        assertTrue(onOwnThread(new PluginLoader("AsyncNative").load(Kicks.class)));
    }

    @Test
    void queuedPluginSendsPacketsAboutEntitiesOnItsOwnThread() throws Exception {
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").load(SendsPackets.class)));
        assertFalse(onOwnThread(new PluginLoader("AsyncNative").load(SendsPackets.class)));
        assertFalse(onRegionThread(new PluginLoader("AsyncQueued").load(SendsPackets.class)));
        assertTrue(onOwnThread(new PluginLoader("AsyncQueued").load(SwingsHand.class)));
    }

    /** 傳送途中的玩家短暫不在任何區域。只有排隊外掛的背景讀取把他當成還在世界裡，核心與標示支援的外掛照實看到。 */
    @Test
    void travellingPlayerIsStillThereForQueuedPluginsOnly() throws Exception {
        final Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        final ServerPlayer player = (ServerPlayer)((sun.misc.Unsafe)access.get(null)).allocateInstance(ServerPlayer.class);
        final Predicate<ServerPlayer> queued = new PluginLoader("AsyncQueued").load(SeesPlayer.class);
        final Predicate<ServerPlayer> supported = new PluginLoader("AsyncNative").load(SeesPlayer.class);
        assertFalse(onOwnThread(() -> queued.test(player)));
        AsyncReads.travel(player, true);
        assertTrue(onOwnThread(() -> queued.test(player)));
        assertFalse(onOwnThread(() -> supported.test(player)));
        assertFalse(onOwnThread(() -> AsyncReads.isTravelling(player)));
        assertFalse(onRegionThread(() -> queued.test(player)));
        LightConeConfig.load(Files.writeString(this.dir.resolve("off.yml"), "plugins:\n  async-access: false\n"));
        assertFalse(onOwnThread(() -> queued.test(player)));
        AsyncReads.travel(player, false);
    }

    /** 人數多減的話，之後傳送途中的玩家會從名單上消失；少減只會變慢。 */
    @Test
    void travellersAreCountedOnce() throws Exception {
        final Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        final ServerPlayer player = (ServerPlayer)((sun.misc.Unsafe)access.get(null)).allocateInstance(ServerPlayer.class);
        final Field field = AsyncReads.class.getDeclaredField("TRAVELLERS");
        field.setAccessible(true);
        final java.util.concurrent.atomic.AtomicInteger count = (java.util.concurrent.atomic.AtomicInteger)field.get(null);
        final int before = count.get();
        AsyncReads.travel(player, false); // 換世界時沒有開始過
        assertEquals(before, count.get());
        AsyncReads.travel(player, true);
        AsyncReads.travel(player, true);
        assertEquals(before + 1, count.get());
        AsyncReads.travel(player, false);
        AsyncReads.travel(player, false); // 失敗後重新加入世界時會再清一次
        assertEquals(before, count.get());
    }

    /** 只有原版指令時，協調器也是啟用的。產生地形等其他執行緒不可以因此走背景的寫法。 */
    @Test
    void onlyScheduledTasksApplyWithoutQueuedPlugins() throws Exception {
        final Field commandsOnly = field("commandsOnly");
        final boolean before = commandsOnly.getBoolean(null);
        commandsOnly.setBoolean(null, true);
        try {
            assertFalse(onOwnThread(AsyncReads::mayApply));
            final Plugin owner = (Plugin)Proxy.newProxyInstance(AsyncReadsTest.class.getClassLoader(), new Class<?>[] {Plugin.class},
                (proxy, method, arguments) -> method.getName().equals("getName") ? "AsyncNative" : null);
            final Callable<Boolean> getsHandle = new PluginLoader("AsyncNative").load(GetsHandle.class);
            // 標示支援的外掛用 BukkitScheduler 排的非同步工作照樣放行
            assertTrue(onOwnThread(() -> {
                AsyncReads.enterTask(owner);
                try {
                    return AsyncReads.mayApply() && getsHandle.call();
                } finally {
                    AsyncReads.exitTask();
                }
            }));
        } finally {
            commandsOnly.setBoolean(null, before);
        }
        assertTrue(onOwnThread(AsyncReads::mayApply));
        assertFalse(onRegionThread(AsyncReads::mayApply));
    }
}
