package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ca.spottedleaf.concurrentutil.map.SWMRLong2ObjectHashTable;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.server.ServerEntityLookup;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import lightcone.region.FreezeGate;
import lightcone.region.NotOwnedException;
import lightcone.region.OwnedQueries;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import sun.misc.Unsafe;

/** 查詢實體之前，範圍內的區域都必須真的停住。權利會因為互相卡在鎖上而借出再歸還，這時對方可能還做到一半。 */
class SearchHoldTest {

    private static final int FAR = 100;
    private static final int ROUNDS = 8;
    private static Unsafe unsafe;

    private ServerLevel world;
    private ThreadedRegionizer<TickRegionData, TickRegionSectionData> regions;
    private volatile boolean operating;
    private SWMRLong2ObjectHashTable<EntityLookup.ChunkSlicesRegion> loaded;

    enum Case {
        /** 外掛已經換到別的區域，只查那裡。 */
        BORROWED,
        /** 同上，範圍另外包含沒有區域的位置。 */
        BORROWED_AND_EMPTY,
        /** 自己的區域和別的區域都在範圍內。 */
        SEVERAL;

        AABB box() {
            return switch (this) {
                case BORROWED -> new AABB(FAR * 16 - 10, 0, -10, FAR * 16 + 10, 10, 10);
                case BORROWED_AND_EMPTY -> new AABB(FAR * 16 - 10, 0, -10, FAR * 16 + 300, 10, 10);
                case SEVERAL -> new AABB(-10, 0, -10, FAR * 16 + 10, 10, 10);
            };
        }
    }

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
    }

    @BeforeEach
    void start() throws Exception {
        active(true);
        this.world = (ServerLevel)unsafe.allocateInstance(ServerLevel.class);
        this.regions = new ThreadedRegionizer<>(8, 0.0, 1, 1, 1, 1, this.world, new Callbacks());
        unsafe.putObject(this.world, unsafe.objectFieldOffset(ServerLevel.class.getField("regioniser")), this.regions);
        final var dragonParts = ServerLevel.class.getDeclaredField("dragonParts");
        unsafe.putObject(this.world, unsafe.objectFieldOffset(dragonParts), dragonParts.getType().getConstructor().newInstance());
        // 只標記區塊已經載入，沒有實體
        this.loaded = new SWMRLong2ObjectHashTable<>(128, 0.5F);
        for (final int chunkX : new int[] {0, FAR}) {
            this.regions.addChunk(chunkX, 0);
            final ChunkEntitySlices slices = new ChunkEntitySlices(this.world, chunkX, 0, FullChunkStatus.FULL, null, 0, 1);
            final EntityLookup.ChunkSlicesRegion area = new EntityLookup.ChunkSlicesRegion();
            area.add(chunkX & 31, slices);
            this.loaded.put(CoordinateUtils.getChunkKey(chunkX >> 5, 0), area);
        }
        final Object lookup = unsafe.allocateInstance(ServerEntityLookup.class);
        unsafe.putObject(lookup, unsafe.objectFieldOffset(EntityLookup.class.getDeclaredField("regions")), this.loaded);
        unsafe.putObject(this.world, unsafe.objectFieldOffset(Level.class.getDeclaredField("entityLookup")), lookup);
    }

    @AfterEach
    void stop() throws Exception {
        active(false);
    }

    private static void active(final boolean value) throws Exception {
        final var field = PluginTiers.class.getDeclaredField("active");
        field.setAccessible(true);
        field.setBoolean(null, value);
    }

    private ThreadedRegion<TickRegionData, TickRegionSectionData> at(final int chunkX) {
        return this.regions.getRegionAtUnsynchronised(chunkX, 0);
    }

    /** 等同 {@link RegionAccess#claim}：取得區域並換過去，省略區域資料。 */
    private void take(final PluginContext context, final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
        RegionAccess.touch(context, region);
        if (this.regions.lightcone$tryBorrow(region) == ThreadedRegionizer.Borrow.TAKEN) {
            context.borrowed.add(region);
        }
        context.latest.put(this.world, region);
        context.region = region;
    }

    @ParameterizedTest
    @EnumSource(Case.class)
    void 對方做到一半時要先等(final Case test) throws Exception {
        for (int round = 0; round < ROUNDS; ++round) {
            this.round(test, false);
        }
    }

    /** 範圍內另外有停放、沒有主人的區塊時，也要先停住對方才開始讀。 */
    @ParameterizedTest
    @EnumSource(Case.class)
    void 有停放的區塊時也要先等(final Case test) throws Exception {
        this.addParked(50, new FreezeGate());
        this.addParked(FAR + 10, new FreezeGate());
        for (int round = 0; round < ROUNDS; ++round) {
            this.round(test, true);
        }
    }

    /** 等同停放開啟時外掛的範圍查詢。 */
    @SuppressWarnings("unchecked")
    private static List<Entity> search(final ServerLevel world, final AABB box) {
        try {
            final var method = OwnedQueries.class.getDeclaredMethod("search", ServerLevel.class, Entity.class, AABB.class, String.class, boolean.class);
            method.setAccessible(true);
            return (List<Entity>)method.invoke(null, world, null, box, "test", true);
        } catch (final java.lang.reflect.InvocationTargetException thrown) {
            if (thrown.getCause() instanceof final RuntimeException cause) {
                throw cause;
            }
            throw new AssertionError(thrown.getCause());
        } catch (final ReflectiveOperationException thrown) {
            throw new AssertionError(thrown);
        }
    }

    /** 停放、沒有主人的區塊，裡面有一個掉落物。 */
    private Entity addParked(final int chunkX, final FreezeGate gate) throws Exception {
        final ItemEntity item = (ItemEntity)unsafe.allocateInstance(ItemEntity.class);
        item.setId(10_000 + chunkX);
        item.setBoundingBox(new AABB(chunkX * 16 + 1, 1, 1, chunkX * 16 + 2, 2, 2));
        final ChunkEntitySlices slices = new ChunkEntitySlices(this.world, chunkX, 0, FullChunkStatus.FULL, null, 0, 1);
        slices.addEntity(item, 0);
        gate.freeze();
        slices.lightcone$parked = gate;
        final long key = CoordinateUtils.getChunkKey(chunkX >> 5, 0);
        EntityLookup.ChunkSlicesRegion area = this.loaded.get(key);
        if (area == null) {
            this.loaded.put(key, area = new EntityLookup.ChunkSlicesRegion());
        }
        area.add(chunkX & 31, slices);
        return item;
    }

    private List<Entity> searchAsQueuedPlugin(final AABB box, final AtomicReference<Integer> references) throws Exception {
        final AtomicReference<Object> result = new AtomicReference<>();
        final Thread thread = new TickThread(() -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> mine = this.at(0);
            RegionAccess.beginRegion(mine, mine);
            final PluginContext context = PluginContext.current();
            context.region = mine;
            PluginCalls.GATE.enter("外掛");
            ++context.depth;
            try {
                result.set(search(this.world, box));
            } catch (final Throwable thrown) {
                result.set(thrown);
            }
            references.set(context.references.size());
            --context.depth;
            PluginCalls.GATE.exit();
            finish(context, mine);
        }, "SearchHoldTest");
        thread.start();
        thread.join(10_000L);
        if (result.get() instanceof final Throwable thrown) {
            throw new AssertionError(thrown);
        }
        @SuppressWarnings("unchecked") final List<Entity> found = (List<Entity>)result.get();
        return found;
    }

    /** 停放的實體要查得到，不為它們建立參照，讀完也不可以擋住喚醒。 */
    @Test
    void 停放的實體查得到而且不建立參照() throws Exception {
        final FreezeGate gate = new FreezeGate();
        final Entity near = this.addParked(20, gate);
        final Entity far = this.addParked(-250, new FreezeGate());
        this.addParked(400, new FreezeGate());
        final AtomicReference<Integer> references = new AtomicReference<>();
        assertEquals(Set.of(near, far), Set.copyOf(this.searchAsQueuedPlugin(new AABB(-5000, 0, -5000, 1000, 10, 5000), references)));
        assertEquals(0, references.get());
        gate.thaw();
    }

    /** 正在喚醒的讀不到，要明確拒絕，不可以當成沒有。 */
    @Test
    void 讀不到停放的實體時拒絕() throws Exception {
        final FreezeGate gate = new FreezeGate();
        this.addParked(20, gate);
        gate.thaw();
        final AssertionError thrown = assertThrows(AssertionError.class, () -> this.searchAsQueuedPlugin(new AABB(-10, 0, -10, 1000, 10, 10), new AtomicReference<>()));
        assertInstanceOf(NotOwnedException.class, thrown.getCause());
    }

    private void round(final Case test, final boolean parked) throws Exception {
        final ThreadedRegion<TickRegionData, TickRegionSectionData> mine = this.at(0);
        final ThreadedRegion<TickRegionData, TickRegionSectionData> other = this.at(FAR);
        final ReentrantLock lock = new ReentrantLock();
        final CountDownLatch locked = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicReference<Boolean> early = new AtomicReference<>();
        this.operating = false;

        final Thread second = new TickThread(() -> {
            RegionAccess.beginRegion(other, other);
            final PluginContext context = PluginContext.current();
            context.region = other;
            lock.lock();
            locked.countDown();
            // 拿著鎖觸發事件，對方拿著權利卡在這把鎖上：權利會借過來，事件結束再還回去
            PluginCalls.GATE.enter("外掛");
            this.operating = true;
            PluginCalls.GATE.exit();
            lock.unlock();
            final long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20L);
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            this.operating = false;
            finish(context, other);
        }, "SearchHoldTest 2");
        final Thread first = new TickThread(() -> {
            RegionAccess.beginRegion(mine, mine);
            final PluginContext context = PluginContext.current();
            context.region = mine;
            PluginCalls.GATE.enter("外掛");
            ++context.depth;
            second.start();
            await(locked);
            LockSupport.parkNanos(2_000_000L);
            this.take(context, other);
            lock.lock();
            lock.unlock();
            try {
                if (parked) {
                    search(this.world, test.box());
                } else {
                    OwnedQueries.mustClip(this.world, test.box());
                }
                early.set(this.operating);
            } finally { // 失敗時也要歸還，才不會影響後面的測試
                --context.depth;
                PluginCalls.GATE.exit();
                finish(context, mine);
            }
        }, "SearchHoldTest 1");
        for (final Thread thread : new Thread[] {first, second}) {
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((at, thrown) -> failure.compareAndSet(null, thrown));
        }
        first.start();
        first.join(10_000L);
        second.join(10_000L);
        if (failure.get() != null) {
            throw new AssertionError(test + " 執行失敗", failure.get());
        }
        assertFalse(first.isAlive() || second.isAlive(), "沒有做完");
        assertEquals(false, early.get(), "對方做到一半就開始讀");
    }

    private static void finish(final PluginContext context, final ThreadedRegion<TickRegionData, TickRegionSectionData> home) {
        context.region = home;
        RegionAccess.releaseBorrowed();
        RegionAccess.endRegion();
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(10L, TimeUnit.SECONDS));
        } catch (final InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    /** 查幾千格時，不可以替沒有區域的位置建立參照，也不必停住任何人。 */
    @Test
    void 只有空地時不停住別人() throws Exception {
        final AtomicReference<String> result = new AtomicReference<>();
        final Thread thread = new TickThread(() -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> mine = this.at(0);
            RegionAccess.beginRegion(mine, mine);
            final PluginContext context = PluginContext.current();
            context.region = mine;
            PluginCalls.GATE.enter("外掛");
            ++context.depth;
            final boolean clip = OwnedQueries.mustClip(this.world, new AABB(-5000, 0, -5000, 1000, 10, 5000));
            result.set("裁切 " + clip + "，獨占 " + context.retained + "，參照 " + context.references.size());
            --context.depth;
            PluginCalls.GATE.exit();
            finish(context, mine);
        }, "SearchHoldTest");
        thread.start();
        thread.join(10_000L);
        assertEquals("裁切 true，獨占 false，參照 0", result.get());
    }

    /** 外掛在自己的背景執行緒上直接讀登記表，Folia 不檢查，所以不可以丟例外。 */
    @Test
    void 背景執行緒照Folia的方式讀登記表() {
        final AABB box = Case.SEVERAL.box();
        assertFalse(OwnedQueries.mayClip(this.world, box));
        assertFalse(OwnedQueries.mustClipLookup(this.world, box));
    }

    /** 標示支援的外掛直接讀登記表，和在 Folia 上一樣得到範圍內所有區域的實體；核心自己的查詢只處理自己的部分。 */
    @Test
    void 只有排隊的外掛讀登記表時停住別人() throws Exception {
        final AtomicReference<String> result = new AtomicReference<>();
        final Thread thread = new TickThread(() -> {
            final ThreadedRegion<TickRegionData, TickRegionSectionData> mine = this.at(0);
            RegionAccess.beginRegion(mine, mine);
            final PluginContext context = PluginContext.current();
            context.region = mine;
            final AABB box = Case.SEVERAL.box();
            final String direct = OwnedQueries.mayClip(this.world, box) + " " + OwnedQueries.mustClipLookup(this.world, box) + " " + context.retained;
            PluginCalls.GATE.enter("外掛");
            ++context.depth;
            final String queued = OwnedQueries.mustClipLookup(this.world, box) + " " + PluginCalls.GATE.isExclusive();
            --context.depth;
            PluginCalls.GATE.exit();
            finish(context, mine);
            result.set(direct + "｜" + queued);
        }, "SearchHoldTest");
        thread.start();
        thread.join(10_000L);
        assertEquals("true false false｜false true", result.get());
    }

    private static final class Callbacks implements ThreadedRegionizer.RegionCallbacks<TickRegionData, TickRegionSectionData> {
        @Override public TickRegionSectionData createNewSectionData(final int x, final int z, final int shift) { return null; }
        @Override public TickRegionData createNewData(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) { return null; }
        @Override public void onRegionCreate(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionDestroy(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionActive(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void onRegionInactive(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {}
        @Override public void preMerge(final ThreadedRegion<TickRegionData, TickRegionSectionData> from, final ThreadedRegion<TickRegionData, TickRegionSectionData> into) {}
        @Override public void preSplit(final ThreadedRegion<TickRegionData, TickRegionSectionData> from, final List<ThreadedRegion<TickRegionData, TickRegionSectionData>> into) {}
    }
}
