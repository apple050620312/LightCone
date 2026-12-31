package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.util.TickThread;
import com.google.common.collect.ImmutableList;
import io.papermc.paper.threadedregions.RegionizedData;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

/** 外掛讀過一次實體之後，結果記在實體上。實體換區塊、換世界、停放，或別人前進過之後，都要重新確認所在的區域。 */
class HeldEntityTest {

    private static final String PLUGIN = "讀取";
    /** 三個互不相連的區域：外掛從 0 執行，實體在 FAR，之後移到 FARTHER。 */
    private static final int FAR = 100;
    private static final int FARTHER = 200;
    /** 做到一半卡在鎖上的區域。 */
    private static final int STUCK = 300;
    private static Unsafe unsafe;

    private interface Body {
        void run() throws Exception;
    }

    private ServerLevel world;
    private ServerLevel other;
    private Entity entity;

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

    private static void active(final boolean value) throws Exception {
        final Field field = PluginTiers.class.getDeclaredField("active");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private static ServerLevel world(final String name) throws Exception {
        final ServerLevel world = (ServerLevel)unsafe.allocateInstance(ServerLevel.class);
        final ThreadedRegionizer<TickRegionData, TickRegionSectionData> regions = new ThreadedRegionizer<>(8, 0.0, 1, 1, 1, 1, world, new Callbacks());
        put(world, ServerLevel.class, "regioniser", regions);
        put(world, Level.class, "dimension", ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace(name)));
        put(world, Level.class, "worldRegionData", new RegionizedData<>(null, region -> data(), new Keep()));
        for (final int x : new int[] {0, FAR, FARTHER, STUCK}) {
            regions.addChunk(x, 0);
        }
        return world;
    }

    private static RegionizedWorldData data() {
        try {
            final RegionizedWorldData data = (RegionizedWorldData)unsafe.allocateInstance(RegionizedWorldData.class);
            put(data, RegionizedWorldData.class, "allEntities", new ReferenceList<>(new Entity[0]));
            return data;
        } catch (final Exception e) {
            throw new AssertionError(e);
        }
    }

    @BeforeEach
    void start() throws Exception {
        active(true);
        this.world = world("held");
        this.other = world("held_other");
        this.entity = (Entity)unsafe.allocateInstance(ArmorStand.class);
        final Vec3 position = new Vec3(FAR * 16 + 8.0, 64.0, 8.0);
        put(this.entity, Entity.class, "level", this.world);
        put(this.entity, Entity.class, "type", EntityTypes.ARMOR_STAND);
        put(this.entity, Entity.class, "dimensions", EntityTypes.ARMOR_STAND.getDimensions());
        put(this.entity, Entity.class, "posLock", new Object());
        put(this.entity, Entity.class, "passengers", ImmutableList.of());
        put(this.entity, Entity.class, "deltaMovement", Vec3.ZERO);
        put(this.entity, Entity.class, "position", position);
        put(this.entity, Entity.class, "blockPosition", BlockPos.containing(position));
        put(this.entity, Entity.class, "chunkPosition", new ChunkPos(FAR, 0));
        put(this.entity, Entity.class, "levelCallback", EntityInLevelCallback.NULL);
        unsafe.putBoolean(this.entity, unsafe.objectFieldOffset(Entity.class.getDeclaredField("firstTick")), true);
        this.entity.setId(1);
    }

    @AfterEach
    void stop() throws Exception {
        active(false);
    }

    private ThreadedRegion<TickRegionData, TickRegionSectionData> region(final ServerLevel in, final int chunkX) {
        return in.regioniser.getRegionAtUnsynchronised(chunkX, 0);
    }

    /** 依序執行幾個工作單位，每個都由區塊 0 所在的區域呼叫排隊的外掛。 */
    private void units(final Body... bodies) throws Exception {
        final Throwable[] failure = {null};
        final ThreadedRegion<TickRegionData, TickRegionSectionData> home = this.region(this.world, 0);
        final TickThread thread = new TickThread(() -> {
            for (final Body body : bodies) {
                RegionAccess.beginRegion(home, home);
                PluginContext.current().region = home;
                PluginContext.current().worldData = data();
                final PluginCalls.Scope scope = PluginCalls.begin(PLUGIN, false);
                try {
                    body.run();
                } catch (final Throwable thrown) {
                    failure[0] = thrown;
                } finally {
                    PluginCalls.exit(scope);
                    PluginContext.current().region = home;
                    RegionAccess.releaseBorrowed();
                    RegionAccess.endRegion();
                }
            }
        }, "HeldEntityTest");
        thread.start();
        thread.join(10_000L);
        assertFalse(thread.isAlive(), "沒有做完");
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
    }

    /**
     * 和 {@link #units} 相同，但另一個區域正做到一半，卡在目前執行緒拿著的鎖上。這時不能讀取整個伺服器，每個區域都要逐一確認。
     */
    private void unitsWhileStuck(final Body... bodies) throws Exception {
        final ReentrantLock lock = new ReentrantLock();
        final ThreadedRegion<TickRegionData, TickRegionSectionData> region = this.region(this.world, STUCK);
        final CountDownLatch locked = new CountDownLatch(1);
        final TickThread other = new TickThread(() -> {
            try {
                locked.await();
            } catch (final InterruptedException e) {
                throw new AssertionError(e);
            }
            RegionAccess.beginRegion(region, region);
            lock.lock();
            lock.unlock();
            RegionAccess.endRegion();
        }, "卡在鎖上");
        other.start();
        final Body[] all = new Body[bodies.length + 2];
        all[0] = () -> {
            lock.lock();
            locked.countDown();
            while (!lock.hasQueuedThreads()) {
                Thread.sleep(1L);
            }
        };
        System.arraycopy(bodies, 0, all, 1, bodies.length);
        all[bodies.length + 1] = lock::unlock;
        this.units(all);
        other.join(10_000L);
        assertFalse(other.isAlive(), "沒有做完");
    }

    /** 讀取之後，實體現在的位置一定已經取得。 */
    private void readAndCheck(final ServerLevel in, final int chunkX) {
        PluginReads.beforeEntity(this.entity);
        final PluginContext context = PluginContext.current();
        assertTrue(RegionAccess.isStopped(context));
        assertNotEquals(context.ticket, context.readsAll, "有人做到一半");
        assertEquals(context.ticket, this.region(in, chunkX).lightcone$ticket, "這個位置還沒有取得");
        assertTrue(PluginReads.isHeld(this.entity));
    }

    /** 其他區域都停在乾淨的地方時，停住的當下就一次確認完。 */
    @Test
    void 停住所有人之後讀取哪裡都不必再找區域() throws Exception {
        this.units(() -> {
            assertFalse(PluginReads.isHeld(this.entity), "還沒有停住任何區域");
            PluginReads.beforeEntity(this.entity);
            final PluginContext context = PluginContext.current();
            assertTrue(RegionAccess.isStopped(context));
            assertEquals(context.ticket, context.readsAll);
            final Object regions = this.world.regioniser;
            put(this.world, ServerLevel.class, "regioniser", null); // 還去找的話會丟出例外
            try {
                assertTrue(PluginReads.isHeld(this.entity));
                this.entity.setPosRaw(FARTHER * 16 + 8.0, 64.0, 8.0, false);
                PluginReads.beforeEntity(this.entity);
                RegionAccess.beforeRead(this.world, FAR, 0);
                this.entity.lightcone$parked = true;
                assertFalse(PluginReads.isHeld(this.entity), "停放中的實體要先回到區域的名單上");
                this.entity.lightcone$parked = false;
            } finally {
                put(this.world, ServerLevel.class, "regioniser", regions);
            }
        });
    }

    @Test
    void 讀取整個伺服器之後修改時仍然要取得那個區域() throws Exception {
        this.units(() -> {
            RegionAccess.claimShared();
            final PluginContext context = PluginContext.current();
            final ThreadedRegion<TickRegionData, TickRegionSectionData> far = this.region(this.world, FAR);
            assertTrue(PluginReads.isHeld(this.entity));
            assertNotEquals(context.ticket, far.lightcone$ticket);
            assertFalse(context.borrowed.contains(far));
            assertTrue(RegionAccess.claim(this.world, FAR, 0));
            assertEquals(context.ticket, far.lightcone$ticket);
            assertTrue(context.borrowed.contains(far));
        });
    }

    @Test
    void 整個伺服器的確認只到有人前進或工作單位結束為止() throws Exception {
        final long[] first = {0L};
        this.units(() -> {
            RegionAccess.claimShared();
            first[0] = PluginContext.current().readsAll;
            assertTrue(PluginReads.isHeld(this.entity));
        }, () -> {
            assertFalse(PluginReads.isHeld(this.entity), "上一個工作單位已經放開");
            RegionAccess.claimShared();
            assertNotEquals(first[0], PluginContext.current().readsAll);
            assertTrue(PluginReads.isHeld(this.entity));
            final Field era = PluginGate.class.getDeclaredField("era");
            era.setAccessible(true);
            era.setLong(PluginCalls.GATE, era.getLong(PluginCalls.GATE) + 1L);
            assertFalse(PluginReads.isHeld(this.entity), "別人前進過");
            RegionAccess.claimShared();
            assertTrue(PluginReads.isHeld(this.entity));
        });
    }

    /** 只取得一個區域時，不知道其他人停在哪裡。 */
    @Test
    void 只取得一個區域時不能讀取整個伺服器() throws Exception {
        this.units(() -> {
            RegionAccess.beforeRead(this.world, FARTHER, 0);
            final PluginContext context = PluginContext.current();
            assertTrue(RegionAccess.isStopped(context));
            assertNotEquals(context.ticket, context.readsAll);
            assertFalse(PluginReads.isHeld(this.entity));
        });
    }

    @Test
    void 確認過之後不再從座標找區域() throws Exception {
        this.unitsWhileStuck(() -> {
            assertFalse(PluginReads.isHeld(this.entity), "還沒有停住任何區域");
            this.readAndCheck(this.world, FAR);
            assertEquals(PluginContext.current().ticket, this.entity.lightcone$held);
            final Object regions = this.world.regioniser;
            put(this.world, ServerLevel.class, "regioniser", null); // 還去找的話會丟出例外
            try {
                assertTrue(PluginReads.isHeld(this.entity));
                PluginReads.beforeEntity(this.entity);
            } finally {
                put(this.world, ServerLevel.class, "regioniser", regions);
            }
        });
    }

    @Test
    void 換到沒有取得的區域之後要重新確認() throws Exception {
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            this.entity.setPosRaw(FARTHER * 16 + 8.0, 64.0, 8.0, false);
            assertEquals(new ChunkPos(FARTHER, 0), this.entity.chunkPosition());
            assertFalse(PluginReads.isHeld(this.entity), "新的位置還沒有取得");
            this.readAndCheck(this.world, FARTHER);
        });
    }

    @Test
    void 在同一個區塊裡移動時紀錄仍然有效() throws Exception {
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            this.entity.setPosRaw(FAR * 16 + 9.0, 70.0, 9.0, false);
            assertEquals(PluginContext.current().ticket, this.entity.lightcone$held);
            assertTrue(PluginReads.isHeld(this.entity));
        });
    }

    @Test
    void 換世界之後要重新確認() throws Exception {
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            this.entity.setLevel(this.other);
            assertFalse(PluginReads.isHeld(this.entity), "另一個世界的同一個座標還沒有取得");
            this.readAndCheck(this.other, FAR);
        });
    }

    @Test
    void 停放中的實體不算已經停住() throws Exception {
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            this.entity.lightcone$parked = true;
            assertFalse(PluginReads.isHeld(this.entity));
            this.entity.lightcone$parked = false;
            assertTrue(PluginReads.isHeld(this.entity));
        });
    }

    /** 紀錄留在實體上，但只對當時那一段獨占有效。 */
    @Test
    void 換了工作單位之後要重新確認() throws Exception {
        final long[] first = {0L};
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            first[0] = this.entity.lightcone$held;
        }, () -> {
            assertEquals(first[0], this.entity.lightcone$held);
            assertFalse(PluginReads.isHeld(this.entity), "上一個工作單位已經放開");
            PluginReads.beforeBlocks(this.world, FARTHER * 16.0, 0.0, FARTHER * 16.0, 0.0);
            assertTrue(RegionAccess.isStopped(PluginContext.current()));
            assertFalse(PluginReads.isHeld(this.entity), "這次只取得別的區域");
            this.readAndCheck(this.world, FAR);
            assertNotEquals(first[0], this.entity.lightcone$held);
        });
    }

    /** 自己卡在鎖上時別人可能前進過，那之後每個區域都要重新確認。 */
    @Test
    void 別人前進過之後要重新確認() throws Exception {
        this.unitsWhileStuck(() -> {
            this.readAndCheck(this.world, FAR);
            final Field era = PluginGate.class.getDeclaredField("era");
            era.setAccessible(true);
            era.setLong(PluginCalls.GATE, era.getLong(PluginCalls.GATE) + 1L);
            assertFalse(PluginReads.isHeld(this.entity));
        });
    }

    private static final class Keep implements RegionizedData.RegioniserCallback<RegionizedWorldData> {
        @Override public void merge(final RegionizedWorldData from, final RegionizedWorldData into, final long fromTickOffset) {}
        @Override public void split(final RegionizedWorldData from, final int chunkToRegionShift, final Long2ReferenceOpenHashMap<RegionizedWorldData> regionToData,
                                    final ReferenceOpenHashSet<RegionizedWorldData> dataSet) {}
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

    /** 外掛問遠處會不會碰撞：停住的區域照實回答，沒載入的地方沒有方塊。只有還沒停住的區域是牆。 */
    @Test
    void farChunksAreNotWallsForThePlugin() throws Exception {
        final TickThread region = new TickThread(() -> {
            assertTrue(lightcone.region.RegionWalls.isWall(this.world, FAR, 0));
        }, "HeldEntityTest");
        final Throwable[] failure = {null};
        region.setUncaughtExceptionHandler((thread, thrown) -> failure[0] = thrown);
        region.start();
        region.join(10_000L);
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
        this.units(() -> {
            assertTrue(lightcone.region.RegionWalls.isWall(this.world, FAR, 0));
            PluginReads.beforeBlocks(this.world, FAR * 16, 0.0, FAR * 16 + 2, 2.0);
            assertFalse(lightcone.region.RegionWalls.isWall(this.world, FAR, 0));
            assertFalse(lightcone.region.RegionWalls.isWall(this.world, 5_000, 0));
        });
    }
}
