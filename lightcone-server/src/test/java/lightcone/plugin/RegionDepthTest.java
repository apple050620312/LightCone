package lightcone.plugin;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import lightcone.config.TestGlobals;
import io.papermc.paper.threadedregions.RegionizedData;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions.TickRegionData;
import io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.locks.StampedLock;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 外掛把堆疊用完時，區域屬於誰也要維持完整。每一種深度都試一次。 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RegionDepthTest {

    private static final int FAR = 100;
    private static Unsafe unsafe;
    private static long worldField;
    private static long dataField;

    @BeforeAll
    static void prepare() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TestGlobals.prepare();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
        worldField = unsafe.objectFieldOffset(TickRegionData.class.getDeclaredField("world"));
        dataField = unsafe.objectFieldOffset(TickRegionData.class.getDeclaredField("regionizedData"));
        StackRoomTest.active(true);
    }

    @AfterAll
    static void deactivate() throws Exception {
        StackRoomTest.active(false);
    }

    private static final class Callbacks implements ThreadedRegionizer.RegionCallbacks<TickRegionData, TickRegionSectionData> {
        @Override public TickRegionSectionData createNewSectionData(final int x, final int z, final int shift) { return null; }
        @Override public TickRegionData createNewData(final ThreadedRegion<TickRegionData, TickRegionSectionData> region) {
            try {
                final TickRegionData data = (TickRegionData)unsafe.allocateInstance(TickRegionData.class);
                unsafe.putObject(data, worldField, region.regioniser.world);
                unsafe.putObject(data, dataField, new Reference2ReferenceOpenHashMap<>());
                return data;
            } catch (final InstantiationException e) {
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

    private static final class Keep implements RegionizedData.RegioniserCallback<RegionizedWorldData> {
        @Override public void merge(final RegionizedWorldData from, final RegionizedWorldData into, final long offset) {}
        @Override public void split(final RegionizedWorldData from, final int shift, final Long2ReferenceOpenHashMap<RegionizedWorldData> regions, final ReferenceOpenHashSet<RegionizedWorldData> all) {}
    }

    private static RegionizedWorldData emptyData() {
        try {
            return (RegionizedWorldData)unsafe.allocateInstance(RegionizedWorldData.class);
        } catch (final InstantiationException e) {
            throw new AssertionError(e);
        }
    }

    private static void put(final Object on, final Class<?> type, final String name, final Object value) throws Exception {
        unsafe.putObject(on, unsafe.objectFieldOffset(type.getDeclaredField(name)), value);
    }

    /** 原點與 {@link #FAR} 各有一個區域。 */
    private static ServerLevel world() throws Exception {
        final ServerLevel world = (ServerLevel)unsafe.allocateInstance(ServerLevel.class);
        final ThreadedRegionizer<TickRegionData, TickRegionSectionData> regions = new ThreadedRegionizer<>(8, 0.0, 1, 1, 1, 1, world, new Callbacks());
        put(world, ServerLevel.class, "regioniser", regions);
        put(world, Level.class, "dimension", ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace("test")));
        put(world, Level.class, "worldRegionData", new RegionizedData<>(null, region -> emptyData(), new Keep()));
        final Object scheduler = unsafe.allocateInstance(ChunkTaskScheduler.class);
        final Object holders = unsafe.allocateInstance(ChunkHolderManager.class);
        put(world, ServerLevel.class, "chunkTaskScheduler", scheduler);
        put(scheduler, ChunkTaskScheduler.class, "chunkHolderManager", holders);
        put(holders, ChunkHolderManager.class, "ticketLockArea", new AreaLock(1));
        regions.addChunk(0, 0);
        regions.addChunk(FAR, 0);
        return world;
    }

    private static ThreadedRegion<TickRegionData, TickRegionSectionData> at(final ServerLevel world, final int chunkX) {
        return world.regioniser.getRegionAtUnsynchronised(chunkX, 0);
    }

    @Test
    void 換回自己的區域時資料也是同一個區域的() throws Exception {
        final ServerLevel world = world();
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            TickRegionScheduler.lightcone$switchRegion(at(world, FAR), null);
            final int overflows = StackRoomTest.everyDepth(() -> TickRegionScheduler.lightcone$switchRegion(at(world, 0), null), where -> {
                assertSame(context.region.getData().lightcone$worldData(), context.worldData, where);
                TickRegionScheduler.lightcone$switchRegion(at(world, FAR), null);
            });
            assertTrue(overflows > 0);
            TickRegionScheduler.lightcone$switchRegion(null, null);
        });
    }

    @Test
    void 已經停住其他區域時取得沒有區域的位置() throws Exception {
        final ServerLevel world = world();
        final Field field = ThreadedRegionizer.class.getDeclaredField("regionLock");
        field.setAccessible(true);
        final StampedLock lock = (StampedLock)field.get(world.regioniser);
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            final ThreadedRegion<TickRegionData, TickRegionSectionData> home = at(world, 0);
            assertTrue(home.tryMarkTicking(() -> false));
            RegionAccess.beginRegion(home, home);
            TickRegionScheduler.lightcone$switchRegion(home, null);
            final int[] place = {1000};
            final PluginCalls.Scope[] scope = new PluginCalls.Scope[1];
            final Runnable stopOthers = () -> {
                scope[0] = PluginCalls.begin("甲", false);
                RegionAccess.claim(world, FAR, 0);
                place[0] += 16;
            };
            stopOthers.run();
            final int overflows = StackRoomTest.everyDepth(() -> RegionAccess.claim(world, place[0], 0), where -> {
                assertFalse(lock.isWriteLocked(), where); // 沒放開的話，這個世界的區域都會停住
                assertEquals(at(world, place[0]) != null, !context.references.isEmpty(), where); // 沒有登記的話永遠不會消失
                PluginCalls.exit(scope[0]);
                RegionAccess.safepoint();
                assertTrue(context.references.isEmpty(), where);
                assertSame(home, context.region, where);
                stopOthers.run();
            }, 12_000, 3); // 上鎖前要留約 64 KB
            assertTrue(overflows > 0);
            PluginCalls.exit(scope[0]);
            RegionAccess.releaseBorrowed();
            RegionAccess.endRegion();
            TickRegionScheduler.lightcone$switchRegion(null, null);
        });
    }
}
