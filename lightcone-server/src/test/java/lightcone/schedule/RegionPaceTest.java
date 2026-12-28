package lightcone.schedule;

import lightcone.config.TestGlobals;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegionScheduler.SchedulerType;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegionPaceTest {

    @Test
    void 要求到下一個tick才生效() {
        final RegionPace pace = new RegionPace();
        pace.pause();
        assertFalse(pace.isPaused());
        assertFalse(pace.beginTick());
        assertTrue(pace.isPaused());
        pace.play();
        pace.beginTick();
        assertFalse(pace.isPaused());
    }

    @Test
    void 衝刺剛好執行要求的次數() {
        final RegionPace pace = new RegionPace();
        pace.sprint(0);
        assertFalse(pace.beginTick());
        pace.sprint(3);
        for (int i = 0; i < 3; ++i) {
            assertTrue(pace.beginTick());
        }
        assertFalse(pace.isSprinting());
        assertFalse(pace.beginTick());
    }

    @Test
    void 可以提早結束衝刺() {
        final RegionPace pace = new RegionPace();
        pace.sprint(100);
        assertTrue(pace.beginTick());
        assertTrue(pace.isSprinting());
        pace.walk();
        assertFalse(pace.beginTick());
        assertFalse(pace.isSprinting());
    }

    @Test
    void 分割後各自獨立() {
        final RegionPace pace = new RegionPace();
        pace.pause();
        pace.sprint(5);
        pace.beginTick();
        final RegionPace copy = pace.copy();
        assertTrue(copy.isPaused());
        assertTrue(copy.isSprinting());
        copy.play();
        copy.walk();
        copy.beginTick();
        assertFalse(copy.isPaused());
        assertTrue(pace.isPaused());
        assertTrue(pace.isSprinting());
    }

    @Test
    void 分割時還沒生效的要求兩邊都要做() {
        final RegionPace pace = new RegionPace();
        pace.pause();
        pace.beginTick();
        pace.play();
        final RegionPace first = pace.copy();
        final RegionPace second = pace.copy();
        first.beginTick();
        second.beginTick();
        assertFalse(first.isPaused());
        assertFalse(second.isPaused());
    }

    @Test
    void 合併時接手還沒生效的要求() {
        final RegionPace from = new RegionPace();
        final RegionPace into = new RegionPace();
        into.pause();
        into.beginTick();
        from.play();
        from.sprint(2);
        into.takeRequests(from);
        assertTrue(into.beginTick());
        assertFalse(into.isPaused());
        assertFalse(from.beginTick());
    }

    @Test
    void 外掛停用時只解除它自己要求的() {
        final RegionPace pace = new RegionPace();
        pace.pause("甲");
        pace.pause("乙");
        pace.sprint(5, "乙");
        pace.beginTick();
        pace.forget("甲");
        pace.beginTick();
        assertTrue(pace.isPaused());
        assertTrue(pace.isSprinting());
        final RegionPace copy = pace.copy();
        copy.forget("乙");
        assertFalse(copy.beginTick());
        assertFalse(copy.isPaused());
        assertTrue(pace.isPaused());
    }

    @Test
    void 區域剛好被合併時要求留給接手的區域() throws Exception {
        TestGlobals.prepare(); // 落後時會讀 misc.catchup-ticks
        final TickRegionScheduler scheduler = new TickRegionScheduler(SchedulerType.EDF, 1);
        scheduler.start();
        final MergedHandle merged = new MergedHandle();
        merged.lightcone$pace().play();
        scheduler.scheduleRegion(merged);
        assertTrue(merged.tried.await(20L, TimeUnit.SECONDS));
        assertTrue(scheduler.halt(true, TimeUnit.SECONDS.toNanos(20L)));

        final RegionPace kept = new RegionPace();
        kept.pause();
        kept.beginTick();
        kept.takeRequests(merged.lightcone$pace());
        kept.beginTick();
        assertFalse(kept.isPaused());
    }

    /** 輪到它執行時，區域剛好併入別的區域。 */
    private static final class MergedHandle extends TickRegionScheduler.RegionScheduleHandle {

        private final CountDownLatch tried = new CountDownLatch(1);

        private MergedHandle() {
            super(null, System.nanoTime());
        }

        @Override
        protected boolean tryMarkTicking() {
            this.markNonSchedulable();
            this.tried.countDown();
            return false;
        }

        @Override
        protected boolean markNotTicking() {
            return false;
        }

        @Override
        protected void tickRegion(final long tickCount, final long startTime, final long scheduledEnd) {
            throw new AssertionError();
        }

        @Override
        protected void runRegionTasks(final BooleanSupplier canContinue) {
            throw new AssertionError();
        }

        @Override
        protected boolean hasIntermediateTasks() {
            return false;
        }
    }
}
