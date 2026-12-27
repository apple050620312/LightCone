package lightcone.schedule;

import static lightcone.schedule.RegionSimulation.MILLI;
import static lightcone.schedule.RegionSimulation.TICK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

final class TickSpacingTest {

    private static final long MINUTE = 1200L * TICK;

    @Test
    void 從同一個區域分出來的區域會錯開() {
        for (int seed = 0; seed < 20; ++seed) {
            final double before = this.simulate(seed, false, 60, MILLI, 5L * MILLI / 2L).others();
            final RegionSimulation after = this.simulate(seed, true, 60, MILLI, 5L * MILLI / 2L);
            assertTrue(before > 9.0, "種子 " + seed + "：原本就沒有擠在一起，" + before);
            assertTrue(after.others() < 2.5, "種子 " + seed + "：執行時平均還有 " + after.others() + " 個別的區域也在執行");
            assertTrue(after.shifts < 60 * 1200 / 50, "種子 " + seed + "：排好之後還挪了 " + after.shifts + " 次");
        }
    }

    @Test
    void 挪的時候最多少執行一個tick() {
        for (int seed = 0; seed < 20; ++seed) {
            final Random random = new Random(seed);
            final RegionSimulation simulation = new RegionSimulation(12, true, RegionSimulation.work(random, 20 + random.nextInt(100), MILLI, 3L * MILLI));
            simulation.run(MINUTE, 0L, random);
            assertTrue(simulation.leastTicks() >= 1199, "種子 " + seed + "：最少的只執行 " + simulation.leastTicks() + " 次");
        }
    }

    @Test
    void 執行緒全部在忙時不挪() {
        for (int seed = 0; seed < 20; ++seed) {
            final Random random = new Random(seed);
            final RegionSimulation simulation = new RegionSimulation(4, true, RegionSimulation.work(random, 60, 4L * MILLI, 8L * MILLI));
            simulation.run(2L * MINUTE, MINUTE, random);
            assertEquals(0, simulation.shifts, "種子 " + seed);
        }
    }

    @Test
    void 各種負載下都不會一直挪() {
        for (int seed = 0; seed < 200; ++seed) {
            final Random random = new Random(seed);
            final LongSupplier[] light = RegionSimulation.work(random, 1 + random.nextInt(60), MILLI / 5L, 3L * MILLI);
            final LongSupplier[] heavy = RegionSimulation.work(random, random.nextInt(4), 10L * MILLI, 45L * MILLI);
            final LongSupplier[] all = Stream.of(light, heavy).flatMap(Stream::of).toArray(LongSupplier[]::new);
            final RegionSimulation simulation = new RegionSimulation(4 + random.nextInt(12), true, all);
            simulation.run(2L * MINUTE, MINUTE, random);
            // 每挪一次少 0.5%，所以挪的次數佔兩成時是 19.98 TPS
            final double share = (double)simulation.shifts / (1200 * all.length);
            assertTrue(share < 0.2, "種子 " + seed + "：" + light.length + " 個輕的、" + heavy.length + " 個重的區域，挪的次數佔 " + share);
        }
    }

    /** 一直在執行的區域佔用的是固定的核心，不管挪到哪裡都會遇到它。 */
    @Test
    void 有區域卡很久時其他區域不會一直挪() {
        for (int stuck = 1; stuck <= 3; ++stuck) {
            for (int seed = 0; seed < 20; ++seed) {
                final Random random = new Random(seed);
                final LongSupplier[] light = RegionSimulation.work(random, 40, MILLI / 2L, 3L * MILLI / 2L);
                final LongSupplier[] all = Stream.concat(Stream.of(light), Stream.generate(() -> (LongSupplier)() -> 2L * MINUTE).limit(stuck)).toArray(LongSupplier[]::new);
                final RegionSimulation simulation = new RegionSimulation(12, true, all);
                simulation.run(2L * MINUTE, MINUTE, random);
                assertTrue(simulation.shifts < 40 * 1200 / 50, stuck + " 個卡住，種子 " + seed + "：其他區域挪了 " + simulation.shifts + " 次");
            }
        }
    }

    private RegionSimulation simulate(final int seed, final boolean spacing, final int count, final long least, final long most) {
        final Random random = new Random(seed);
        final RegionSimulation simulation = new RegionSimulation(12, spacing, RegionSimulation.work(random, count, least, most));
        simulation.run(2L * MINUTE, MINUTE, random);
        return simulation;
    }
}
