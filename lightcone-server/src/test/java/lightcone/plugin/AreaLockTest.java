package lightcone.plugin;

import ca.spottedleaf.concurrentutil.lock.ReentrantAreaLock;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.task.ChunkProgressionTask;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ThreadedTicketLevelPropagator;
import lightcone.config.LightConeConfig;
import lightcone.config.TestGlobals;
import lightcone.config.TestWorlds;
import it.unimi.dsi.fastutil.longs.Long2ByteLinkedOpenHashMap;
import io.papermc.paper.threadedregions.RegionizedTaskQueue;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 堆疊用完時，區塊系統的鎖也要放開。 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AreaLockTest {

    @TempDir
    Path dir;

    @BeforeAll
    static void prepare() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap(); // 區塊系統會用到票券的種類
        TestGlobals.prepare();
    }

    @AfterEach
    void restore() throws Exception {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private static boolean fits(final Runnable body) {
        try {
            body.run();
            return true;
        } catch (final StackOverflowError tooSmall) {
            return false;
        }
    }

    /** 從要得最少的排到最多的。後面的都可能包含前面的。 */
    private static List<Runnable> checks() {
        final AreaLock lock = new AreaLock(4);
        return List.of(
            () -> AreaLock.makeRoomForBlock(Blocks.STONE.defaultBlockState(), Blocks.DIRT.defaultBlockState()),
            AreaLock::makeRoomToTrack,
            () -> lock.unlock(lock.lock(0, 0)),
            AreaLock::makeRoomForEntity,
            AreaLock::makeRoomToRemove,
            AreaLock::makeRoom,
            AreaLock::makeRoomToLoad,
            AreaLock::makeRoomToMove
        );
    }

    /** 剩下不到 {@code levels} 層時，每一種確認各自通不通過。前幾輪讓程式先編譯完，框架的大小才固定。 */
    private static List<Boolean> near(final int levels) throws Exception {
        final List<Runnable> checks = checks();
        final List<Boolean> result = new ArrayList<>();
        StackRoomTest.onTickThread(() -> {
            for (int round = 0; round < 6; ++round) {
                result.clear();
                StackRoomTest.whenShort(levels, () -> {
                    for (final Runnable check : checks) {
                        result.add(fits(check));
                    }
                });
            }
        });
        return result;
    }

    @Test
    void 外層的事情要的空間比裡面多() throws Exception {
        final int[] rooms = {24, 50, 100, 121, 137, 153, 169, 200, 256};
        for (int enough = 0; enough < rooms.length; ++enough) {
            final List<Boolean> expected = new ArrayList<>();
            for (int i = 0; i < rooms.length - 1; ++i) {
                expected.add(i < enough);
            }
            assertEquals(expected, near(rooms[enough]), "剩下 " + rooms[enough] + " 層");
        }
    }

    /** 登記在分段 (-2, {@code sectionY}, -3) 的實體，世界的分段是 -4 到 19。 */
    private static Entity registeredAt(final int sectionY) throws Exception {
        final Field access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        final sun.misc.Unsafe unsafe = (sun.misc.Unsafe)access.get(null);
        final ServerLevel world = TestWorlds.world();
        unsafe.putInt(world, unsafe.objectFieldOffset(Level.class.getDeclaredField("minSectionY")), -4);
        unsafe.putInt(world, unsafe.objectFieldOffset(Level.class.getDeclaredField("maxSectionY")), 19);
        final Entity entity = (Entity)unsafe.allocateInstance(Marker.class);
        unsafe.putObject(entity, unsafe.objectFieldOffset(Entity.class.getDeclaredField("level")), world);
        final ChunkSystemEntity registered = (ChunkSystemEntity)entity;
        registered.moonrise$setChunkStatus(FullChunkStatus.ENTITY_TICKING);
        registered.moonrise$setSectionX(-2);
        registered.moonrise$setSectionY(sectionY);
        registered.moonrise$setSectionZ(-3);
        return entity;
    }

    /** 堆疊不夠時，這些座標（每三個一組）各自會不會被擋下。 */
    private static List<Boolean> stopped(final Entity entity, final double... positions) throws Exception {
        final List<Boolean> result = new ArrayList<>();
        StackRoomTest.onTickThread(() -> {
            for (int round = 0; round < 6; ++round) {
                result.clear();
                StackRoomTest.whenShort(100, () -> {
                    for (int i = 0; i < positions.length; i += 3) {
                        final int at = i;
                        result.add(!fits(() -> AreaLock.makeRoomToCross(entity, positions[at], positions[at + 1], positions[at + 2])));
                    }
                });
            }
        });
        return result;
    }

    @Test
    void 座標換到別的區塊時才確認() throws Exception {
        final Entity entity = registeredAt(4);
        assertEquals(List.of(false, false, false), stopped(entity, -32.0, 64.0, -48.0, -16.01, 79.99, -32.01, -20.0, 70.0, -40.0), "同一個分段");
        assertEquals(List.of(true, true), stopped(entity, -32.01, 64.0, -40.0, -16.0, 64.0, -40.0), "X 換了");
        assertEquals(List.of(true, true), stopped(entity, -20.0, 64.0, -48.01, -20.0, 64.0, -32.0), "Z 換了");
        assertEquals(List.of(true, true), stopped(entity, -20.0, 63.99, -40.0, -20.0, 80.0, -40.0), "高度換了");
    }

    @Test
    void 超出世界高度的實體登記在最高或最低的分段() throws Exception {
        assertEquals(List.of(false, false, true), stopped(registeredAt(19), -20.0, 5000.0, -40.0, -20.0, 320.0, -40.0, -20.0, 303.0, -40.0), "上面");
        assertEquals(List.of(false, false, true), stopped(registeredAt(-4), -20.0, -5000.0, -40.0, -20.0, -65.0, -40.0, -20.0, -48.0, -40.0), "下面");
    }

    /** 核心每個 tick 會問很多次有沒有工作，沒有工作時不必確認。 */
    @Test
    @SuppressWarnings("unchecked")
    void 佇列裡有工作時才確認() throws Exception {
        final RegionizedTaskQueue.RegionTaskQueueData data = new RegionizedTaskQueue.RegionTaskQueueData(null, null);
        final Field field = data.getClass().getDeclaredField("tickTaskQueue");
        field.setAccessible(true);
        final Object queue = field.get(data);
        final Field tasks = queue.getClass().getDeclaredField("queues");
        tasks.setAccessible(true);
        final Field destroyed = queue.getClass().getDeclaredField("isDestroyed");
        destroyed.setAccessible(true);
        final ArrayDeque<Object> last = ((ArrayDeque<Object>[])tasks.get(queue))[((Object[])tasks.get(queue)).length - 1];
        StackRoomTest.onTickThread(() -> {
            StackRoomTest.whenShort(100, () -> assertFalse(data.executeTickTask()));
            last.add("工作");
            StackRoomTest.whenShort(100, () -> assertThrows(StackOverflowError.class, data::executeTickTask));
            assertEquals(1, last.size()); // 還沒取出來
            last.clear();
        });
        destroyed.setBoolean(queue, true);
        assertThrows(IllegalStateException.class, data::executeTickTask);
    }

    @Test
    void 沒有登記在世界裡的實體不確認() throws Exception {
        final Entity entity = registeredAt(4);
        ((ChunkSystemEntity)entity).moonrise$setChunkStatus(null);
        assertEquals(List.of(false, false), stopped(entity, 5000.0, 64.0, 5000.0, -20.0, 200.0, -40.0));
    }

    /** 剩下不到 {@code levels} 層時，這幾種改方塊各自通不通過。 */
    private static List<Boolean> blocks(final int levels) throws Exception {
        final BlockState air = Blocks.AIR.defaultBlockState();
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockState chest = Blocks.CHEST.defaultBlockState();
        final BlockState tnt = Blocks.TNT.defaultBlockState();
        final BlockState pumpkin = Blocks.JACK_O_LANTERN.defaultBlockState();
        final BlockState sponge = Blocks.SPONGE.defaultBlockState();
        final List<Boolean> result = new ArrayList<>();
        StackRoomTest.onTickThread(() -> {
            for (int round = 0; round < 6; ++round) {
                result.clear();
                StackRoomTest.whenShort(levels, () -> {
                    result.add(fits(() -> AreaLock.makeRoomForBlock(stone, stone)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(stone, air)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(air, stone)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(chest, air)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(stone, chest)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(air, tnt)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(air, pumpkin)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(air, sponge)));
                    result.add(fits(() -> AreaLock.makeRoomForBlock(tnt, air)));
                });
            }
        });
        return result;
    }

    @Test
    void 改方塊只要剛好夠用的空間() throws Exception {
        assertEquals(List.of(true, false, false, false, false, false, false, false, false), blocks(24), "沒有改變時不確認");
        assertEquals(List.of(true, true, true, false, false, false, false, false, true), blocks(41), "拿掉 TNT 不會加入實體");
        assertEquals(List.of(true, true, true, false, false, false, false, false, true), blocks(137), "方塊實體會掉出內容，TNT 會點燃，南瓜會組成傀儡，海綿吸水時海帶會掉落");
        assertEquals(List.of(true, true, true, true, true, true, true, true, true), blocks(153));
    }

    @Test
    void 開始前確認過的途中上鎖不再照平常的標準() throws Exception {
        final AreaLock lock = new AreaLock(4);
        final AtomicInteger done = new AtomicInteger();
        final Runnable body = () -> {
            lock.unlock(lock.lock(0, 0));
            done.incrementAndGet();
        };
        final Runnable checked = () -> {
            AreaLock.beginChecked();
            try {
                body.run();
            } finally {
                AreaLock.endChecked();
            }
        };
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            assertThrows(StackOverflowError.class, () -> StackRoomTest.whenShort(50, body));
            assertEquals(0, done.get());
            StackRoomTest.whenShort(50, checked);
            assertEquals(1, done.get());
            assertThrows(StackOverflowError.class, () -> StackRoomTest.whenShort(12, checked), "沒有先確認過的呼叫者");
            assertEquals(1, done.get(), "空間太小時連開始都不行");

            assertEquals(0, context.areaLocks, "連開始都沒有時不可以加一");
            AreaLock.beginChecked();
            assertEquals(1, context.areaLocks);
            AreaLock.endChecked();
            assertEquals(0, context.areaLocks, "少減一次的話，之後永遠不能存取別的區域");
            assertThrows(StackOverflowError.class, () -> StackRoomTest.whenShort(50, body), "之後又照平常的標準");
        });
        checked.run(); // 不是執行區域的執行緒
        assertEquals(2, done.get());
    }

    @Test
    void 關閉時不確認() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "crash-protection:\n  reserve-stack: false\n"));
        assertFalse(near(100).contains(false));
        assertFalse(blocks(8).contains(false));
    }

    @Test
    void 已經持有鎖時不確認() throws Exception {
        final AreaLock lock = new AreaLock(4);
        StackRoomTest.onTickThread(() -> {
            final ReentrantAreaLock.Node node = lock.lock(0, 0);
            try {
                StackRoomTest.whenShort(100, () -> {
                    AreaLock.makeRoomToMove();
                    lock.unlock(lock.lock(100, 100)); // 外層可能改到一半，在這裡丟出例外反而會停在一半
                });
            } finally {
                lock.unlock(node);
            }
            assertThrows(StackOverflowError.class, () -> StackRoomTest.whenShort(100, () -> lock.lock(0, 0)));
        });
    }

    @Test
    void 區域的tick結束時一定沒有持有() throws Exception {
        final AreaLock lock = new AreaLock(4);
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            AreaLock.afterTick();
            assertEquals(0, context.areaLocks);
            lock.lock(0, 0); // 沒有放開
            assertEquals(1, context.areaLocks);
            AreaLock.afterTick();
            assertEquals(0, context.areaLocks, "多出來的話，之後永遠不能存取別的區域");
        });
        AreaLock.afterTick(); // 不是執行區域的執行緒
    }

    @Test
    void 放開時出錯也要減掉數量() throws Exception {
        final AreaLock lock = new AreaLock(4);
        StackRoomTest.onTickThread(() -> {
            lock.lock(0, 0);
            assertEquals(1, PluginContext.current().areaLocks);
            assertThrows(NullPointerException.class, () -> lock.unlock(null));
            assertEquals(0, PluginContext.current().areaLocks);
        });
    }

    @Test
    void 堆疊不夠時不取走要更新的票券() throws Exception {
        final AreaLock tickets = new AreaLock(4);
        final AreaLock scheduling = new AreaLock(4);
        final AtomicInteger updated = new AtomicInteger();
        final ThreadedTicketLevelPropagator levels = new ThreadedTicketLevelPropagator() {
            @Override
            protected void processLevelUpdates(final Long2ByteLinkedOpenHashMap updates) {
                updated.addAndGet(updates.size());
            }

            @Override
            protected void processSchedulingUpdates(final Long2ByteLinkedOpenHashMap updates, final List<ChunkProgressionTask> tasks,
                                                    final List<NewChunkHolder> changed) {}
        };
        StackRoomTest.onTickThread(() -> {
            final ReentrantAreaLock.Node node = tickets.lock(0, 0);
            try {
                levels.setSource(0, 0, 20);
            } finally {
                tickets.unlock(node);
            }
            for (final int room : new int[] {100, 121, 150}) { // 上鎖之前就不夠、上鎖時才不夠
                assertThrows(StackOverflowError.class,
                    () -> StackRoomTest.whenShort(room, () -> levels.performUpdates(tickets, scheduling, new ArrayList<>(), new ArrayList<>())));
            }
            assertEquals(0, updated.get());
            assertTrue(levels.performUpdates(tickets, scheduling, new ArrayList<>(), new ArrayList<>())); // 取走卻沒做完的話，會一直等在這裡
        });
        assertTrue(updated.get() > 0);
    }

    @Test
    void 每一種深度都放得開() throws Exception {
        final AreaLock lock = new AreaLock(4);
        final AtomicInteger done = new AtomicInteger();
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            final int overflows = StackRoomTest.everyDepth(() -> {
                final ReentrantAreaLock.Node node = lock.lock(0, 0, 2);
                try {
                    final ReentrantAreaLock.Node inner = lock.lock(3, 3); // 已經持有一把，不會再確認
                    lock.unlock(inner);
                    done.incrementAndGet();
                } finally {
                    lock.unlock(node);
                }
            }, where -> {
                assertEquals(0, context.areaLocks, where); // 沒有減到的話，這條執行緒之後永遠不能存取別的區域
                assertFalse(lock.isHeldByCurrentThread(0, 0, 2), where);
            }, 12_000, 3);
            assertTrue(overflows > 0);
        });
        assertTrue(done.get() > 0);
    }

    @Test
    void 先確認過的事情裡面再上鎖一定夠() throws Exception {
        final List<Runnable> checks = checks();
        StackRoomTest.onTickThread(() -> {
            final boolean[] started = new boolean[1];
            for (int i = 1; i < checks.size(); ++i) {
                final int outer = i;
                final int overflows = StackRoomTest.everyDepth(() -> {
                    started[0] = false;
                    checks.get(outer).run();
                    started[0] = true; // 這裡改了別的資料
                    for (int inner = 0; inner < outer; ++inner) {
                        checks.get(inner).run();
                    }
                    started[0] = false;
                }, where -> assertFalse(started[0], "第 " + outer + " 種，" + where), 15_000, 31);
                assertTrue(overflows > 0);
            }
        });
    }
}
