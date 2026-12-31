package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import com.google.common.collect.ImmutableList;
import lightcone.config.LightConeConfig;
import lightcone.region.ForeignMoves;
import lightcone.region.NotOwnedException;
import lightcone.tracker.ConnectionBatchTest;
import lightcone.tracker.TrackerPass;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import io.papermc.paper.threadedregions.RegionizedData;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.Vec3;
import org.bukkit.plugin.PluginDescriptionFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

/** 標示支援的外掛直接把實體的座標改到別的區域：借不到兩邊時，必須在改變任何狀態之前丟出例外。 */
class NativeMoveTest {

    private static final int FAR = 100;
    private static final int GLOBAL = Integer.MIN_VALUE;
    private static final Vec3 HERE = new Vec3(8.0, 64.0, 8.0);
    private static Unsafe unsafe;

    @TempDir
    Path dir;
    private ServerLevel world;
    private ThreadedRegionizer<TickRegionData, TickRegionSectionData> regions;
    private Entity entity;

    /** 由外掛的類別載入器載入，模擬外掛直接改座標。 */
    public static final class Mover implements UnaryOperator<Object> {
        @Override
        public Object apply(final Object entity) {
            if (entity instanceof final Supplier<?> work) {
                return work.get();
            }
            ((Entity)entity).setPosRaw(FAR * 16 + 8.0, 64.0, 8.0, false);
            return null;
        }
    }

    private abstract static class Loader extends ClassLoader implements ConfiguredPluginClassLoader {
        Loader(final ClassLoader parent) {
            super(parent);
        }
    }

    @SuppressWarnings("unchecked")
    private static UnaryOperator<Object> plugin() throws Exception {
        final String name = Mover.class.getName();
        final PluginDescriptionFile meta = new PluginDescriptionFile("Mover", "1", "x.Main");
        final ClassLoader loader = new Loader(NativeMoveTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String wanted, final boolean resolve) throws ClassNotFoundException {
                if (!wanted.equals(name)) {
                    return super.loadClass(wanted, resolve);
                }
                try (InputStream in = this.getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    final byte[] code = in.readAllBytes();
                    return this.defineClass(name, code, 0, code.length);
                } catch (final java.io.IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }

            @Override public io.papermc.paper.plugin.configuration.PluginMeta getConfiguration() { return meta; }
            @Override public Class<?> loadClass(final String wanted, final boolean resolve, final boolean global, final boolean libraries) throws ClassNotFoundException { return this.loadClass(wanted, resolve); }
            @Override public void init(final org.bukkit.plugin.java.JavaPlugin plugin) {}
            @Override public org.bukkit.plugin.java.JavaPlugin getPlugin() { return null; }
            @Override public io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup getGroup() { return null; }
            @Override public void close() {}
        };
        return (UnaryOperator<Object>)loader.loadClass(name).getConstructor().newInstance();
    }

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
    }

    private static void put(final Object on, final Class<?> type, final String name, final Object value) throws Exception {
        unsafe.putObject(on, unsafe.objectFieldOffset(type.getDeclaredField(name)), value);
    }

    @BeforeEach
    void start() throws Exception {
        this.configure(true);
        active(true);
        PluginWaits.newPatience = () -> StopPatience.toResume(java.util.Map.of("app", "別的外掛")); // 測試裡沒有外掛清單
        this.world = (ServerLevel)unsafe.allocateInstance(ServerLevel.class);
        this.regions = new ThreadedRegionizer<>(8, 0.0, 1, 1, 1, 1, this.world, new Callbacks());
        put(this.world, ServerLevel.class, "regioniser", this.regions);
        put(this.world, ServerLevel.class, "lightcone$state", new lightcone.world.WorldState());
        put(this.world, Level.class, "dimension", ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace("test")));
        put(this.world, Level.class, "worldRegionData", new RegionizedData<>(null, region -> this.data(this.isHome(region)), new Keep()));
        this.regions.addChunk(0, 0);
        this.regions.addChunk(FAR, 0);
        this.entity = (Entity)unsafe.allocateInstance(ArmorStand.class);
        put(this.entity, Entity.class, "level", this.world);
        put(this.entity, Entity.class, "type", EntityTypes.ARMOR_STAND);
        put(this.entity, Entity.class, "posLock", new Object());
        put(this.entity, Entity.class, "passengers", ImmutableList.of());
        this.entity.setId(1);
        put(this.entity, Entity.class, "deltaMovement", Vec3.ZERO);
        put(this.entity, Entity.class, "position", HERE);
        put(this.entity, Entity.class, "blockPosition", BlockPos.containing(HERE));
        put(this.entity, Entity.class, "chunkPosition", new ChunkPos(0, 0));
        unsafe.putBoolean(this.entity, unsafe.objectFieldOffset(Entity.class.getDeclaredField("firstTick")), true);
        put(this.entity, Entity.class, "levelCallback", new EntityInLevelCallback() { // 和實體登記相同：座標已經改了才檢查
            @Override
            public void onMove() {
                TickThread.ensureTickThread(NativeMoveTest.this.world, NativeMoveTest.this.entity.chunkPosition().x(), 0, "Cannot move entity off-main");
            }

            @Override
            public void onRemove(final Entity.RemovalReason reason) {}
        });
    }

    @AfterEach
    void stop() throws Exception {
        active(false);
        final Field reported = NativeAccess.class.getDeclaredField("REPORTED");
        reported.setAccessible(true);
        ((Set<?>)reported.get(null)).clear();
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
        PluginWaits.newPatience = StopPatience::toResume;
    }

    /** 實體登記在這個區域。 */
    private boolean isHome(final TickRegionData region) {
        return this.entity != null && region == this.regions.getRegionAtUnsynchronised(this.entity.moonrise$getSectionX(), 0).getData();
    }

    private RegionizedWorldData data(final boolean here) {
        try {
            final RegionizedWorldData data = (RegionizedWorldData)unsafe.allocateInstance(RegionizedWorldData.class);
            final ReferenceList<Entity> entities = new ReferenceList<>(new Entity[0]);
            if (here) {
                entities.add(this.entity);
            }
            put(data, RegionizedWorldData.class, "allEntities", entities);
            put(data, RegionizedWorldData.class, "lightcone$tracker", new TrackerPass("測試"));
            return data;
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    private void configure(final boolean borrow) throws Exception {
        final Path file = this.dir.resolve(borrow + ".yml");
        Files.writeString(file, "plugins:\n  borrow-regions: " + borrow + "\n");
        LightConeConfig.load(file);
    }

    private static void active(final boolean value) throws Exception {
        final Field field = PluginTiers.class.getDeclaredField("active");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private interface Body {
        void run() throws Exception;
    }

    /** 在 chunkX 所在的區域裡執行，實體登記在 0。{@link #GLOBAL} 是全域執行緒，沒有目前區域。 */
    private void inRegion(final int chunkX, final Body body) throws Exception {
        final Throwable[] failure = {null};
        final ThreadedRegion<TickRegionData, TickRegionSectionData> region =
            chunkX == GLOBAL ? null : this.regions.getRegionAtUnsynchronised(chunkX, 0);
        final TickThread thread = new TickThread(() -> {
            RegionAccess.beginRegion(region, region == null ? "全域" : region);
            PluginContext.current().region = region;
            PluginContext.current().worldData = region == null ? null : this.data(chunkX == 0);
            try {
                body.run();
            } catch (final Throwable thrown) {
                failure[0] = thrown;
            } finally {
                PluginContext.current().region = region;
                RegionAccess.releaseBorrowed();
                RegionAccess.endRegion();
            }
        }, "NativeMoveTest " + chunkX);
        thread.start();
        thread.join(10_000L);
        assertFalse(thread.isAlive(), "沒有做完");
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
    }

    @Test
    void 借不到權杖時不改變座標() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread other = new TickThread(() -> {
            RegionAccess.beginRegion(null, "別人");
            PluginCalls.GATE.enter("別人");
            held.countDown();
            try {
                release.await();
            } catch (final InterruptedException e) {
                throw new AssertionError(e);
            }
            PluginCalls.GATE.exit();
            RegionAccess.releaseBorrowed();
            RegionAccess.endRegion();
        }, "別人");
        other.start();
        held.await();
        try {
            this.inRegion(0, () -> assertThrows(NotOwnedException.class, () -> plugin.apply(this.entity)));
        } finally {
            release.countDown();
            other.join();
        }
        this.assertUntouched();
    }

    @Test
    void 已經放棄或拿著區塊系統的鎖時也不改變座標() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        this.inRegion(0, () -> {
            final PluginContext context = PluginContext.current();
            context.lent = true;
            NativeAccess.giveUp(context);
            assertThrows(NotOwnedException.class, () -> plugin.apply(this.entity));
            context.lent = false;
            context.gaveUp = false;
            context.areaLocks = 1;
            assertThrows(NotOwnedException.class, () -> plugin.apply(this.entity));
            context.areaLocks = 0;
        });
        this.assertUntouched();
    }

    /** 目的地是自己的區域，實體卻在別的區域。只檢查目的地的話會改到一半。 */
    @Test
    void 目的地是自己的區域時也要先取得實體所在的區域() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        this.inRegion(FAR, () -> {
            PluginContext.current().areaLocks = 1;
            assertThrows(NotOwnedException.class, () -> plugin.apply(this.entity));
            PluginContext.current().areaLocks = 0;
        });
        this.assertUntouched();
    }

    @Test
    void 核心自己移動或關閉開關時照原本的流程() throws Exception {
        this.inRegion(0, () -> {
            assertEquals(DirectMoves.Next.CHECK, DirectMoves.before(this.entity, FAR * 16 + 8.0, 64.0, 8.0));
            assertFalse(PluginCalls.GATE.hasToken());
        });
        this.configure(false);
        final UnaryOperator<Object> plugin = plugin();
        this.inRegion(0, () -> assertThrows(NotOwnedException.class, () -> plugin.apply(this.entity)));
        assertEquals(FAR, this.entity.chunkPosition().x(), "原本是改了座標之後才檢查");
    }

    @Test
    void 做完之後恢復原本的狀態而且例外的種類一致() throws Exception {
        this.inRegion(0, () -> {
            final PluginContext context = PluginContext.current();
            context.mode = PluginContext.SUSPENDED;
            assertTrue(NativeAccess.perform(PluginContext::inPluginCode));
            assertTrue(context.isSuspended());
            assertEquals(0, context.depth);
            context.mode = 0;
            assertThrows(NotOwnedException.class, () -> NativeAccess.perform(() -> {
                throw new CrossRegionConflictException("Mover", "等不到");
            }));
            assertTrue(context.gaveUp);
            assertEquals(0, context.depth);
            context.depth = 1; // 外層是排隊的外掛，由它的相容層處理
            assertThrows(CrossRegionConflictException.class, () -> NativeAccess.perform(() -> {
                throw new CrossRegionConflictException("Mover", "等不到");
            }));
            context.depth = 0;
        });
    }

    /** 載入期間核心會檢查別的位置。換回原本的區域的話，借來的區域就沒有人執行載入工作。 */
    @Test
    void 等待借來的區域載入區塊時不會換回原本的區域() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            final Supplier<Object> load = () -> {
                assertFalse(RegionAccess.mustVisit(this.world, 0, 0)); // 自己的區域照原本的方式等
                assertTrue(RegionAccess.mustVisit(this.world, FAR, 0));
                return RegionAccess.visit(this.world, FAR, 0, () -> {
                    assertFalse(RegionAccess.mustVisit(this.world, FAR, 0));
                    TickThread.isTickThreadFor(this.world, 0, 0);
                    assertSame(far, TickRegionScheduler.getCurrentRegion());
                    return "載入";
                });
            };
            assertFalse(RegionAccess.mustVisit(this.world, FAR, 0)); // 核心自己呼叫時照樣丟出例外
            assertEquals("載入", plugin.apply(load));
            assertTrue(TickThread.isTickThreadFor(this.world, 0, 0));
            assertSame(home, TickRegionScheduler.getCurrentRegion());
            assertEquals("載入", plugin.apply(load)); // 已經取得過
        });
        this.configure(false);
        this.inRegion(0, () -> assertEquals(false, plugin.apply((Supplier<Object>)() -> RegionAccess.mustVisit(this.world, FAR, 0))));
    }

    /** 目的地沒有實體，也不需要真的建立區塊。 */
    private static final class NoChunks extends EntityLookup {
        private NoChunks() {
            super(null, null);
        }

        @Override public ChunkEntitySlices getChunk(final int chunkX, final int chunkZ) { return null; }
        @Override public ChunkEntitySlices getOrCreateChunk(final int chunkX, final int chunkZ) { return null; }
        @Override public boolean canRemoveEntity(final Entity entity) { return true; }
        @Override protected Boolean blockTicketUpdates() { return null; }
        @Override protected void setBlockTicketUpdates(final Boolean value) {}
        @Override protected void checkThread(final int chunkX, final int chunkZ, final String reason) {}
        @Override protected void checkThread(final Entity entity, final String reason) {}
        @Override protected ChunkEntitySlices createEntityChunk(final int chunkX, final int chunkZ, final boolean transientChunk) { return null; }
        @Override protected void onEmptySlices(final int chunkX, final int chunkZ) {}
        @Override protected void entitySectionChangeCallback(final Entity entity, final int oldSectionX, final int oldSectionY, final int oldSectionZ,
            final int newSectionX, final int newSectionY, final int newSectionZ) {}
        @Override protected void addEntityCallback(final Entity entity) {}
        @Override protected void removeEntityCallback(final Entity entity) {}
        @Override protected void entityStartLoaded(final Entity entity) {}
        @Override protected void entityEndLoaded(final Entity entity) {}
        @Override protected void entityStartTicking(final Entity entity) {}
        @Override protected void entityEndTicking(final Entity entity) {}
        @Override protected boolean screenEntity(final Entity entity, final boolean fromDisk, final boolean event) { return true; }
    }

    /** 和實體登記相同的檢查。記下寫入座標時的目前區域。 */
    private final class Registered implements EntityInLevelCallback {
        private final List<ThreadedRegion<TickRegionData, TickRegionSectionData>> written = new ArrayList<>();

        @Override
        public int lightcone$beforeMove() {
            final Entity entity = NativeMoveTest.this.entity;
            if (TickThread.isTickThreadFor(entity)) {
                return ForeignMoves.ALLOW;
            }
            TickThread.ensureTickThread(entity, "Cannot move entity off-main");
            return ForeignMoves.acquired(entity, this);
        }

        @Override
        public void onMove() {
            this.written.add(TickRegionScheduler.getCurrentRegion());
        }

        @Override
        public void onRemove(final Entity.RemovalReason reason) {}
    }

    private Registered register() throws Exception {
        put(this.world, Level.class, "entityLookup", unsafe.allocateInstance(NoChunks.class));
        put(this.entity, Entity.class, "dimensions", EntityTypes.ARMOR_STAND.getDimensions());
        this.regions.addChunk(-FAR, 0);
        final Registered registered = new Registered();
        this.entity.setLevelCallback(registered);
        return registered;
    }

    /** 取得兩邊之後，目前區域是目的地。這時再確認一次擁有權會換回出發的那一邊，換來換去永遠不會寫入。 */
    @Test
    void 借到兩邊的區域後直接寫入座標() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        for (final int home : new int[] {-FAR, 0, FAR}) {
            this.start();
            final Registered registered = this.register();
            this.inRegion(home, () -> plugin.apply(this.entity));
            assertEquals(new Vec3(FAR * 16 + 8.0, 64.0, 8.0), this.entity.position());
            assertEquals(List.of(this.regions.getRegionAtUnsynchronised(FAR, 0)), registered.written, "寫入時目前區域是目的地，從 " + home);
        }
    }

    @Test
    void 排隊的外掛把實體移到別的區域時直接寫入座標() throws Exception {
        for (final int home : new int[] {GLOBAL, -FAR, 0, FAR}) {
            this.start();
            final Registered registered = this.register();
            this.inRegion(home, () -> {
                final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
                this.entity.setPosRaw(FAR * 16 + 8.0, 64.0, 8.0, false);
                PluginCalls.exit(queued);
            });
            assertEquals(new Vec3(FAR * 16 + 8.0, 64.0, 8.0), this.entity.position());
            assertEquals(List.of(this.regions.getRegionAtUnsynchronised(FAR, 0)), registered.written, "寫入時目前區域是目的地，從 " + home);
        }
    }

    /** 實體和目的地都在另一個區域，不算跨區。 */
    @Test
    void 在別的區域裡移動時先換到那個區域() throws Exception {
        final Registered registered = this.register();
        put(this.entity, Entity.class, "position", new Vec3(FAR * 16 - 8.0, 64.0, 8.0));
        put(this.entity, Entity.class, "blockPosition", BlockPos.containing(this.entity.position()));
        put(this.entity, Entity.class, "chunkPosition", new ChunkPos(FAR - 1, 0));
        this.entity.moonrise$setSectionX(FAR - 1);
        this.regions.addChunk(FAR - 1, 0);
        this.inRegion(-FAR, () -> {
            final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
            this.entity.setPosRaw(FAR * 16 + 8.0, 64.0, 8.0, false);
            PluginCalls.exit(queued);
        });
        assertEquals(new Vec3(FAR * 16 + 8.0, 64.0, 8.0), this.entity.position());
        assertEquals(List.of(this.regions.getRegionAtUnsynchronised(FAR, 0)), registered.written);
    }

    private record Empty() implements Packet<PacketListener> {
        @Override
        public PacketType<? extends Packet<PacketListener>> type() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void handle(final PacketListener listener) {
            throw new UnsupportedOperationException();
        }
    }

    /** 外掛接管的連線：交給網路執行緒之前，先在目前的執行緒執行外掛的監聽器。 */
    private static Connection intercepted(final Runnable listener) throws Exception {
        ConnectionBatchTest.configuration();
        final ClassLoader plugin = new ClassLoader(NativeMoveTest.class.getClassLoader()) {};
        final Object loop = Proxy.newProxyInstance(plugin, new Class<?>[] {EventLoop.class}, (proxy, method, args) -> switch (method.getName()) {
            case "inEventLoop" -> false;
            case "execute" -> {
                listener.run();
                yield null;
            }
            default -> throw new UnsupportedOperationException(method.getName());
        });
        final Connection connection = new Connection(PacketFlow.SERVERBOUND);
        connection.channel = (Channel)Proxy.newProxyInstance(plugin, new Class<?>[] {Channel.class}, (proxy, method, args) -> switch (method.getName()) {
            case "isOpen" -> true;
            case "eventLoop" -> loop;
            default -> throw new UnsupportedOperationException(method.getName());
        });
        connection.preparing = false;
        return connection;
    }

    /** 排隊的外掛生成穿著裝備的生物時，核心會在加入世界的途中送出封包。之後的步驟要繼續在原本的區域做。 */
    @Test
    void 外掛的封包監聽器換到別的區域之後要換回來() throws Exception {
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final int[] heard = {0};
        final Connection connection = intercepted(() -> {
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            assertSame(far, TickRegionScheduler.getCurrentRegion());
            heard[0]++;
        });
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
            connection.send(new Empty());
            assertSame(home, TickRegionScheduler.getCurrentRegion(), "在排隊的外掛裡");
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            connection.send(new Empty());
            assertSame(far, TickRegionScheduler.getCurrentRegion(), "外掛自己換過去的不變");
            PluginCalls.exit(queued);
            assertSame(home, TickRegionScheduler.getCurrentRegion());
            connection.send(new Empty()); // 外掛結束了，但獨占保留到這次執行結束
            assertSame(home, TickRegionScheduler.getCurrentRegion(), "核心還持有獨占");
        });
        assertEquals(3, heard[0]);
    }

    @Test
    void 標示支援的外掛在途中取得權利之後要換回來() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final Connection connection = intercepted(() -> plugin.apply((Supplier<Object>)() -> {
            assertTrue(NativeAccess.claim(this.world, FAR, 0));
            assertSame(far, TickRegionScheduler.getCurrentRegion());
            return null;
        }));
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            for (int i = 0; i < 2; i++) { // 第二次已經取得過
                connection.send(new Empty());
                assertSame(home, TickRegionScheduler.getCurrentRegion());
            }
        });
    }

    /** 核心在外掛裡執行別的外掛的物件時，剩下的步驟也要在原本的區域做。 */
    @Test
    void 在外掛裡執行別的外掛的物件之後要換回來() throws Exception {
        final Object target = plugin();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
            final PluginCalls.Scope scope = PluginCalls.enterObject(target);
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            assertSame(far, TickRegionScheduler.getCurrentRegion());
            PluginCalls.leaveObject(scope, target, 0);
            assertSame(home, TickRegionScheduler.getCurrentRegion());
            assertTrue(PluginContext.inPluginCode());
            PluginCalls.exit(queued);
        });
    }

    /**
     * 事件裡排在排隊的外掛旁邊、標示支援的監聽者借用過別的區域之後，換回它開始時的區域：核心可能是在別的區域觸發事件，不一定是這個工作
     * 單位原本的區域。輪到排隊的外掛，或沒有外掛時都不換。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 標示支援的監聽者借用過別的區域之後換回開始時的區域(final boolean away) throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final org.bukkit.plugin.Plugin owner = (org.bukkit.plugin.Plugin)Proxy.newProxyInstance(NativeMoveTest.class.getClassLoader(),
            new Class<?>[] {org.bukkit.plugin.Plugin.class}, (proxy, method, args) -> method.getName().equals("getName") ? "標示支援" : null);
        final org.bukkit.plugin.RegisteredListener listener = new org.bukkit.plugin.RegisteredListener(new org.bukkit.event.Listener() {},
            (ignored, event) -> {}, org.bukkit.event.EventPriority.NORMAL, owner, false);
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            assertFalse(PluginCalls.returnToListener());
            final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
            if (away) {
                assertTrue(RegionAccess.claim(this.world, FAR, 0));
            }
            final ThreadedRegion<TickRegionData, TickRegionSectionData> start = away ? far : home;
            final PluginCalls.Scope event = PluginCalls.begin("排隊", false);
            assertFalse(PluginCalls.returnToListener(), "排隊的外掛");
            final PluginCalls.Scope turn = PluginCalls.enterListener(event, listener);
            assertFalse(PluginCalls.returnToListener(), "還沒借用");
            for (int i = 0; i < 2; i++) {
                plugin.apply((Supplier<Object>)() -> {
                    assertTrue(NativeAccess.claim(this.world, away ? 0 : FAR, 0));
                    return null;
                });
                assertSame(away ? home : far, TickRegionScheduler.getCurrentRegion());
                assertTrue(PluginCalls.returnToListener());
                assertSame(start, TickRegionScheduler.getCurrentRegion());
                assertFalse(PluginCalls.returnToListener(), "已經換回來");
            }
            PluginCalls.exit(turn);
            PluginCalls.exit(event);
            assertSame(start, TickRegionScheduler.getCurrentRegion());
            PluginCalls.exit(queued);
            assertNull(PluginContext.current().scope);
            assertFalse(PluginCalls.returnToListener());
        });
    }

    /** 沒有記下區域的呼叫裡，別人的監聽器可能替目前的執行緒取得獨占。 */
    @Test
    void 途中才由別人取得獨占時也要換回來() throws Exception {
        this.inRegion(0, () -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
            final PluginCalls.Scope held = PluginCalls.held();
            assertNull(held);
            final PluginCalls.Scope queued = PluginCalls.begin("排隊", false);
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            PluginCalls.exit(queued);
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            PluginCalls.leave(held);
            assertSame(home, TickRegionScheduler.getCurrentRegion());
        });
    }

    private void assertUntouched() {
        assertEquals(HERE, this.entity.position());
        assertEquals(new ChunkPos(0, 0), this.entity.chunkPosition());
        assertEquals(BlockPos.containing(HERE), this.entity.blockPosition());
    }

    /** 從別的區域拿走物品、停下來等、再放回去：放回時收到例外的話，物品就不見了。等的期間那個區域可能和別的區域合併。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 停下來等之後仍然可以存取先前借過的區域(final boolean merge) throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final int near = FAR + 24;
        for (int x = near; x < near + 12; ++x) {
            this.regions.addChunk(x, 0);
        }
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final ThreadedRegion<TickRegionData, TickRegionSectionData> next = this.regions.getRegionAtUnsynchronised(near, 0);
        assertNotSame(far, next);
        // 合併時留下哪一個不固定，所以兩個都要借
        final Supplier<Object> both = () -> NativeAccess.claim(this.world, FAR, 0) && NativeAccess.claim(this.world, near, 0);
        this.inRegion(0, () -> {
            assertEquals(true, plugin.apply(both));
            assertTrue(PluginCalls.GATE.isExclusive());
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final TickThread other = new TickThread(() -> {
                RegionAccess.beginRegion(null, "別人");
                PluginCalls.GATE.enter("別人");
                if (merge) {
                    for (int x = FAR + 1; x < near; ++x) {
                        this.regions.addChunk(x, 0);
                    }
                }
                PluginCalls.GATE.exit();
                RegionAccess.releaseBorrowed();
                RegionAccess.endRegion();
                future.complete("好");
            }, "別人");
            other.start();
            assertEquals("好", plugin.apply((Supplier<Object>)() -> PluginWaits.join(future)));
            other.join();
            assertEquals(merge, this.regions.getRegionAtUnsynchronised(FAR, 0) == this.regions.getRegionAtUnsynchronised(near, 0));
            assertTrue(PluginCalls.GATE.isExclusive());
            assertEquals(true, plugin.apply(both));
            assertTrue(TickThread.isTickThreadFor(this.world, near, 0));
        });
        assertEquals(ThreadedRegionizer.Borrow.TAKEN, this.regions.lightcone$tryBorrow(this.regions.getRegionAtUnsynchronised(FAR, 0)), "用完要還回去");
    }

    /**
     * 外掛借了別的區域、存取時核心又在那裡觸發事件，事件裡的外掛停下來等：那個區域做到一半，不可以讓它自己執行，也不可以讓別人存取。已經做完、
     * 只是自己停下來等的話照常放開，它等的可能就是那個區域的工作；事件開始之後監聽者自己借的也一樣。
     *
     * <p>核心可以同時處理好幾個區域而不換目前區域，例如爆炸波及邊界另一側的實體，所以不能只看目前區域。
     */
    @ParameterizedTest
    @ValueSource(strings = {"沒有事件", "監聽者自己借", "目前區域", "不是目前區域"})
    void 核心在借來的區域做到一半時不放開那個區域(final String kind) throws Exception {
        final boolean nested = kind.endsWith("目前區域");
        final boolean switched = !kind.equals("不是目前區域");
        final UnaryOperator<Object> plugin = plugin();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final long limit = PluginCalls.GATE.midwayLimit;
        PluginCalls.GATE.midwayLimit = 20_000_000L;
        final boolean[] reached = new boolean[1];
        final ThreadedRegionizer.Borrow[] borrow = new ThreadedRegionizer.Borrow[1];
        try {
            this.inRegion(0, () -> {
                final PluginContext context = PluginContext.current();
                final ThreadedRegion<TickRegionData, TickRegionSectionData> home = TickRegionScheduler.getCurrentRegion();
                PluginCalls.Scope scope = null;
                if (kind.equals("監聽者自己借")) {
                    PluginCalls.GATE.keepToken("Mover", 5_000_000_000L); // 事件開始之前已經取得權利
                    context.lent = true;
                    scope = PluginCalls.held();
                    assertNotNull(scope);
                }
                assertEquals(true, plugin.apply((Supplier<Object>)() -> NativeAccess.claim(this.world, FAR, 0)));
                assertSame(far, TickRegionScheduler.getCurrentRegion());
                if (!switched) {
                    TickRegionScheduler.lightcone$switchRegion(home, null);
                }
                final CompletableFuture<Object> future = new CompletableFuture<>();
                final TickThread other = new TickThread(() -> {
                    RegionAccess.beginRegion(null, "別人");
                    PluginCalls.GATE.enter("別人");
                    try {
                        PluginCalls.GATE.touchForeign(far);
                        reached[0] = true;
                    } catch (final CrossRegionConflictException expected) {
                        reached[0] = false;
                    }
                    borrow[0] = this.regions.lightcone$tryBorrow(far);
                    if (borrow[0] == ThreadedRegionizer.Borrow.TAKEN) {
                        this.regions.lightcone$releaseBorrowed(far);
                    }
                    PluginCalls.GATE.exit();
                    RegionAccess.releaseBorrowed();
                    RegionAccess.endRegion();
                    future.complete("好");
                }, "別人");
                other.start();
                if (nested) {
                    scope = PluginCalls.held();
                }
                assertEquals(nested ? java.util.Set.of(far) : java.util.Set.of(), java.util.Set.copyOf(PluginCalls.halfway(context)));
                assertEquals("好", plugin.apply((Supplier<Object>)() -> PluginWaits.join(future)));
                assertSame(switched ? far : home, TickRegionScheduler.getCurrentRegion());
                PluginCalls.exit(scope);
                assertEquals(java.util.Set.of(), java.util.Set.copyOf(PluginCalls.halfway(context)));
                other.join();
                assertTrue(PluginCalls.GATE.isExclusive());
                assertTrue(PluginCalls.GATE.mayAccess(far), "核心剩下的步驟還要存取那裡");
            });
        } finally {
            PluginCalls.GATE.midwayLimit = limit;
        }
        assertEquals(!nested, reached[0]);
        assertEquals(nested ? ThreadedRegionizer.Borrow.ALREADY_TICKING : ThreadedRegionizer.Borrow.TAKEN, borrow[0]);
        assertEquals(ThreadedRegionizer.Borrow.TAKEN, this.regions.lightcone$tryBorrow(far), "用完要還回去");
    }

    /** 核心同時在兩個借來的區域做到一半，例如爆炸波及兩邊的實體：兩個都要停著，不可以只停住最早借的那個。 */
    @Test
    void 核心在好幾個借來的區域做到一半時都不放開() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final int near = FAR + 24;
        for (int x = near; x < near + 12; ++x) {
            this.regions.addChunk(x, 0);
        }
        final List<ThreadedRegion<TickRegionData, TickRegionSectionData>> both = List.of(
            this.regions.getRegionAtUnsynchronised(FAR, 0), this.regions.getRegionAtUnsynchronised(near, 0));
        assertNotSame(both.getFirst(), both.getLast());
        final long limit = PluginCalls.GATE.midwayLimit;
        PluginCalls.GATE.midwayLimit = 20_000_000L;
        final List<Object> reached = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            this.inRegion(0, () -> {
                assertEquals(true, plugin.apply((Supplier<Object>)() -> NativeAccess.claim(this.world, FAR, 0) && NativeAccess.claim(this.world, near, 0)));
                final PluginCalls.Scope scope = PluginCalls.held();
                final CompletableFuture<Object> future = new CompletableFuture<>();
                final TickThread other = new TickThread(() -> {
                    RegionAccess.beginRegion(null, "別人");
                    PluginCalls.GATE.enter("別人");
                    for (final ThreadedRegion<TickRegionData, TickRegionSectionData> region : both) {
                        try {
                            PluginCalls.GATE.touchForeign(region);
                            reached.add("第 " + (both.indexOf(region) + 1) + " 個可以存取");
                        } catch (final CrossRegionConflictException expected) {
                            // 停著，核心還在那裡做到一半
                        }
                        if (this.regions.lightcone$tryBorrow(region) == ThreadedRegionizer.Borrow.TAKEN) {
                            this.regions.lightcone$releaseBorrowed(region);
                            reached.add("第 " + (both.indexOf(region) + 1) + " 個解除了標記");
                        }
                    }
                    PluginCalls.GATE.exit();
                    RegionAccess.releaseBorrowed();
                    RegionAccess.endRegion();
                    future.complete("好");
                }, "別人");
                other.start();
                assertEquals("好", plugin.apply((Supplier<Object>)() -> PluginWaits.join(future)));
                PluginCalls.exit(scope);
                other.join();
            });
        } finally {
            PluginCalls.GATE.midwayLimit = limit;
        }
        assertEquals(List.of(), reached);
    }

    /** 正要放開借來的區域時丟出例外：獨占還在手上，已經解除標記的區域要標回來，不然它會在核心以為停著的時候執行或合併。 */
    @Test
    void 放開借來的區域途中丟出例外時要恢復標記() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        final int near = FAR + 24;
        for (int x = near; x < near + 12; ++x) {
            this.regions.addChunk(x, 0);
        }
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final ThreadedRegion<TickRegionData, TickRegionSectionData> next = this.regions.getRegionAtUnsynchronised(near, 0);
        this.inRegion(0, () -> {
            final PluginContext context = PluginContext.current();
            assertEquals(true, plugin.apply((Supplier<Object>)() -> NativeAccess.claim(this.world, FAR, 0) && NativeAccess.claim(this.world, near, 0)));
            assertEquals(java.util.List.of(far, next), context.borrowed);
            this.regions.lightcone$releaseBorrowed(far); // 之後再放開一次就會丟出例外
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final TickThread other = new TickThread(() -> {
                RegionAccess.beginRegion(null, "別人");
                PluginCalls.GATE.enter("別人");
                PluginCalls.GATE.exit();
                RegionAccess.releaseBorrowed();
                RegionAccess.endRegion();
            }, "別人");
            other.start();
            assertThrows(IllegalStateException.class, () -> plugin.apply((Supplier<Object>)() -> PluginWaits.join(future)));
            assertTrue(PluginCalls.GATE.isExclusive());
            assertEquals(java.util.Set.of(far, next), java.util.Set.copyOf(context.borrowed));
            assertEquals(ThreadedRegionizer.Borrow.ALREADY_TICKING, this.regions.lightcone$tryBorrow(next));
            assertEquals(ThreadedRegionizer.Borrow.ALREADY_TICKING, this.regions.lightcone$tryBorrow(far));
            assertSame(next, TickRegionScheduler.getCurrentRegion());
            assertEquals(java.util.List.of(), context.paused);
        });
        assertEquals(ThreadedRegionizer.Borrow.TAKEN, this.regions.lightcone$tryBorrow(next), "用完要還回去");
    }

    /**
     * 確認過實體所在的區域之後，結果用編號記在實體上。停下來等的期間讓別人先走過的話，實體可能已經不在那裡，舊的編號不可以再用。
     */
    @Test
    void 停下來等而讓別人先走之後要重新確認實體() throws Exception {
        final UnaryOperator<Object> plugin = plugin();
        this.place(FAR);
        this.inRegion(0, () -> {
            final PluginContext context = PluginContext.current();
            assertEquals(true, plugin.apply((Supplier<Object>)() -> NativeAccess.claim(this.world, FAR, 0)));
            assertTrue(PluginReads.isHeld(this.entity));
            final long before = context.ticket;
            assertEquals(before, this.entity.lightcone$held);
            final CompletableFuture<Object> future = new CompletableFuture<>();
            final TickThread other = new TickThread(() -> {
                RegionAccess.beginRegion(null, "別人");
                PluginCalls.GATE.enter("別人");
                PluginCalls.GATE.exit();
                RegionAccess.releaseBorrowed();
                RegionAccess.endRegion();
                future.complete("好");
            }, "別人");
            other.start();
            assertEquals("好", plugin.apply((Supplier<Object>)() -> PluginWaits.join(future)));
            other.join();
            assertTrue(PluginCalls.GATE.isExclusive());
            assertFalse(PluginReads.isHeld(this.entity), "拿回獨占之後，也不可以沿用等待之前的結果");
            assertEquals(true, plugin.apply((Supplier<Object>)() -> NativeAccess.claim(this.world, FAR, 0)));
            assertNotEquals(before, context.ticket);
            assertTrue(PluginReads.isHeld(this.entity));
            assertEquals(context.ticket, this.entity.lightcone$held);
        });
    }

    private void place(final int chunkX) throws Exception {
        final Vec3 position = new Vec3(chunkX * 16 + 8.0, HERE.y(), 8.0);
        put(this.entity, Entity.class, "position", position);
        put(this.entity, Entity.class, "blockPosition", BlockPos.containing(position));
        put(this.entity, Entity.class, "chunkPosition", new ChunkPos(chunkX, 0));
    }

    private static final class Keep implements RegionizedData.RegioniserCallback<RegionizedWorldData> {
        @Override public void merge(final RegionizedWorldData from, final RegionizedWorldData into, final long fromTickOffset) {}
        @Override public void split(final RegionizedWorldData from, final int chunkToRegionShift, final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData, final ReferenceOpenHashSet<RegionizedWorldData> dataSet) {}
    }

    private static final class Callbacks implements ThreadedRegionizer.RegionCallbacks<TickRegionData, TickRegionSectionData> {
        @Override public TickRegionSectionData createNewSectionData(final int x, final int z, final int shift) { return null; }
        @Override public TickRegionData createNewData(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
            try {
                final TickRegionData data = (TickRegionData)unsafe.allocateInstance(TickRegionData.class);
                put(data, TickRegionData.class, "world", region.regioniser.world);
                put(data, TickRegionData.class, "regionizedData", new Reference2ReferenceOpenHashMap<>());
                return data;
            } catch (final Exception e) {
                throw new AssertionError(e);
            }
        }
        @Override public void onRegionCreate(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionDestroy(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionActive(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionInactive(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void preMerge(final ThreadedRegion<TickRegionData, TickRegionSectionData> from, final ThreadedRegion<TickRegionData, TickRegionSectionData> into) {}
        @Override public void preSplit(final ThreadedRegion<TickRegionData, TickRegionSectionData> from, final List<ThreadedRegion<TickRegionData, TickRegionSectionData>> into) {}
    }

    /** 核心通知外掛時，外掛等先前存取過的區域或全域的工作：它們停著，所以等不到。訊息要說是哪個外掛、在等什麼。 */
    @ParameterizedTest
    @ValueSource(strings = {"區域", "全域"})
    void 等先前存取過的地方時會放棄並說明是誰(final String kind) throws Exception {
        final boolean global = kind.equals("全域");
        final UnaryOperator<Object> plugin = plugin();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.regions.getRegionAtUnsynchronised(FAR, 0);
        final Object handle = RegionizedServer.getGlobalTickData();
        final CompletableFuture<Object> future = new CompletableFuture<>();
        final CompletableFuture<Boolean> early = new CompletableFuture<>();
        final AtomicBoolean ended = new AtomicBoolean();
        final long limit = PluginWaits.endlessNanos;
        PluginWaits.endlessNanos = 300_000_000L;
        try {
            this.inRegion(0, () -> {
                assertEquals(true, plugin.apply((Supplier<Object>)() -> global ? NativeAccess.claimAll() : NativeAccess.claim(this.world, FAR, 0)));
                new TickThread(() -> {
                    RegionAccess.beginRegion(global ? null : far, handle);
                    early.complete(!ended.get());
                    future.complete("好");
                    RegionAccess.endRegion();
                }, "別人").start();
                final PluginCalls.Scope scope = PluginCalls.held();
                final String message = assertThrows(NotOwnedException.class,
                    () -> plugin.apply((Supplier<Object>)() -> PluginWaits.join(future))).getMessage();
                assertTrue(message.startsWith("外掛 Mover 停下來等 java.util.concurrent.CompletableFuture（join，"), message);
                assertEquals(global, message.contains("全域 tick"), message);
                assertFalse(future.isDone());
                assertTrue(PluginCalls.GATE.mayAccess(global ? handle : far), "放棄之後還可以把東西放回去");
                PluginCalls.exit(scope);
                ended.set(true);
            });
        } finally {
            PluginWaits.endlessNanos = limit;
        }
        assertFalse(early.get(10L, TimeUnit.SECONDS), "還停著的時候就開始執行了");
        assertEquals("好", future.get(10L, TimeUnit.SECONDS));
    }
}
