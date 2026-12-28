package lightcone.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.canvasmc.canvas.WorldUnloadResult;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import lightcone.config.TestWorlds;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

/** 外掛在自己的區域要求卸載世界時，由全域 tick 開始；不論有沒有開始，外掛都一定會收到一次結果。 */
class AsyncUnloadTest {

    private final List<WorldUnloadResult> results = new ArrayList<>();
    private ServerLevel world;
    private Field scheduler;
    private Object previous;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void prepare() throws ReflectiveOperationException {
        this.world = TestWorlds.world();
        final Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        final Unsafe unsafe = (Unsafe)access.get(null);
        unsafe.putObject(this.world, unsafe.objectFieldOffset(ServerLevel.class.getDeclaredField("lightcone$state")), new WorldState());
        this.scheduler = TickRegions.class.getDeclaredField("scheduler");
        this.scheduler.setAccessible(true);
        this.previous = this.scheduler.get(null);
        this.scheduler.set(null, new TickRegionScheduler(TickRegionScheduler.SchedulerType.EDF, 1)); // 沒有啟動，由測試自己執行全域的工作
    }

    @AfterEach
    void restore() throws ReflectiveOperationException {
        this.runGlobal();
        this.scheduler.set(null, this.previous);
        final Field closed = AsyncUnload.class.getDeclaredField("closed");
        closed.setAccessible(true);
        closed.setBoolean(null, false);
    }

    private void runGlobal() throws ReflectiveOperationException {
        final Field field = RegionizedServer.class.getDeclaredField("globalTickQueue");
        field.setAccessible(true);
        final Queue<?> queue = (Queue<?>)field.get(RegionizedServer.getInstance());
        Runnable task;
        while ((task = (Runnable)queue.poll()) != null) {
            task.run();
        }
    }

    private void request() {
        AsyncUnload.requestLater(null, this.world, true, this.results::add);
    }

    @Test
    void 全域tick才開始並回報() throws Exception {
        assertTrue(this.world.lightcone$state.startUnloading());
        this.request();
        assertEquals(List.of(), this.results);
        this.runGlobal();
        assertEquals(List.of(WorldUnloadResult.FAIL_ALREADY_UNLOADING), this.results);
        AsyncUnload.refuseForShutdown();
        assertEquals(1, this.results.size(), "只能回報一次");
    }

    @Test
    void 還沒開始就關閉伺服器時也會回報() throws Exception {
        this.request();
        AsyncUnload.refuseForShutdown();
        assertEquals(List.of(WorldUnloadResult.FAIL_IS_SHUTDOWN), this.results);
        this.runGlobal();
        assertEquals(1, this.results.size(), "回報過就不可以再開始");
        assertTrue(this.world.lightcone$state.startUnloading(), "世界沒有留下正在卸載的標記");
    }

    @Test
    void 全域tick結束之後才要求的當場回報() throws Exception {
        AsyncUnload.refuseForShutdown();
        this.request();
        assertEquals(List.of(WorldUnloadResult.FAIL_IS_SHUTDOWN), this.results);
        this.runGlobal();
        assertEquals(1, this.results.size());
        assertTrue(this.world.lightcone$state.startUnloading(), "世界沒有留下正在卸載的標記");
    }

    @Test
    void 還沒開始就關閉伺服器時不動別人的標記() {
        assertTrue(this.world.lightcone$state.startUnloading());
        this.request();
        AsyncUnload.refuseForShutdown();
        assertFalse(this.world.lightcone$state.startUnloading(), "別人還在卸載");
    }
}
