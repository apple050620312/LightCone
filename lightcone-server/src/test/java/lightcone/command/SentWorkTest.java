package lightcone.command;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import lightcone.plugin.CrossRegionConflictException;
import org.junit.jupiter.api.Test;

class SentWorkTest {

    private final SentWork sent = new SentWork();
    /** 對象所在的區域還沒輪到的工作。 */
    private final ArrayDeque<Runnable> region = new ArrayDeque<>();
    private final List<String> done = new ArrayList<>();
    /** 已經開始載入區塊的。 */
    private final List<String> loaded = new ArrayList<>();

    private SentWork.Step send(final String source, final String command) {
        final SentWork.Step step = this.sent.add(source, SentWork.Place.of(command), () -> true, () -> this.done.add(command));
        this.region.add(step);
        return step;
    }

    /** 停住其他區域、當場做完的指令。 */
    private void exclusive(final String source, final String command) {
        this.sent.finish(source);
        this.done.add(command);
    }

    /** 建構子只給協調器使用。 */
    private static CrossRegionConflictException conflict() {
        try {
            final var constructor = CrossRegionConflictException.class.getDeclaredConstructor(String.class, String.class);
            constructor.setAccessible(true);
            return constructor.newInstance("測試", "對方做到一半");
        } catch (final ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void tickRegion() {
        while (!this.region.isEmpty()) {
            this.region.poll().run();
        }
    }

    @Test
    void 當場做完的指令之前先做完同一個來源交出去的() {
        this.send("主控台", "clear");
        this.send("主控台", "give");
        this.exclusive("主控台", "loot");
        this.tickRegion();
        assertEquals(List.of("clear", "give", "loot"), this.done);
    }

    @Test
    void 區域已經做過的不會再做一次() {
        this.send("主控台", "clear");
        this.tickRegion();
        this.exclusive("主控台", "loot");
        assertEquals(List.of("clear", "loot"), this.done);
    }

    @Test
    void 不動別的來源交出去的() {
        this.send("玩家", "clear");
        this.exclusive("主控台", "loot");
        assertEquals(List.of("loot"), this.done);
        this.tickRegion();
        assertEquals(List.of("loot", "clear"), this.done);
    }

    @Test
    void 對方做到一半時留給它所在的區域() {
        this.region.add(this.sent.add("主控台", SentWork.Place.of(new Object()), () -> {
            throw conflict();
        }, () -> this.done.add("clear")));
        this.send("主控台", "give");
        this.exclusive("主控台", "loot");
        assertEquals(List.of("give", "loot"), this.done);
        this.tickRegion();
        assertEquals(List.of("give", "loot", "clear"), this.done);
    }

    @Test
    void 對象已經不在時留給它的排程器通知() {
        final SentWork.Step step = this.sent.add("主控台", SentWork.Place.of(new Object()), () -> false, () -> this.done.add("enchant"));
        this.exclusive("主控台", "loot");
        assertTrue(step.drop()); // 通知時才取消，最後的回應才不會少算一個
        assertEquals(List.of("loot"), this.done);
        assertTrue(this.sent.isEmpty());
    }

    @Test
    void 取消之後兩邊都不執行() {
        final SentWork.Step step = this.send("主控台", "clear");
        assertTrue(step.drop());
        assertFalse(step.drop());
        this.exclusive("主控台", "loot");
        this.tickRegion();
        assertEquals(List.of("loot"), this.done);
    }

    @Test
    void 前面的出錯時後面的照常執行() {
        this.region.add(this.sent.add("主控台", SentWork.Place.of(new Object()), () -> true, () -> {
            throw new IllegalStateException("測試");
        }));
        this.region.add(this.sent.add("主控台", SentWork.Place.of(new Object()), () -> {
            throw new IllegalStateException("取得對象時出錯");
        }, () -> this.done.add("不該執行")));
        this.send("主控台", "give");
        assertDoesNotThrow(() -> this.exclusive("主控台", "loot"));
        this.tickRegion();
        assertEquals(List.of("give", "loot"), this.done);
    }

    @Test
    void 做到一半時衝突不會再做一次() {
        this.region.add(this.sent.add("主控台", SentWork.Place.of(new Object()), () -> true, () -> {
            this.done.add("clear");
            throw conflict();
        }));
        this.exclusive("主控台", "loot");
        this.tickRegion();
        assertEquals(List.of("clear", "loot"), this.done);
    }

    @Test
    void 執行途中又下指令時不會重複也不會漏() {
        this.region.add(this.sent.add("主控台", SentWork.Place.of(new Object()), () -> true, () -> {
            this.done.add("tp");
            this.exclusive("主控台", "事件裡的 loot");
        }));
        this.send("主控台", "give");
        this.exclusive("主控台", "data");
        this.tickRegion();
        assertEquals(List.of("tp", "give", "事件裡的 loot", "data"), this.done);
    }

    @Test
    void 使用現在才知道的資料執行() {
        final SentWork.Step step = this.sent.add("主控台", SentWork.Place.of(new Object()), () -> true, () -> this.done.add("沒有載入好的區塊"));
        step.run(() -> this.done.add("載入好的區塊"));
        this.exclusive("主控台", "clone");
        assertEquals(List.of("載入好的區塊", "clone"), this.done);
    }

    private static SentWork.Place chunks(final Object level, final int from, final int to, final boolean loads) {
        return new SentWork.Place(level, from, to, from, to, loads);
    }

    /** @return 區塊載入完成時執行 */
    private Runnable load(final Object level, final int from, final int to, final String command) {
        final SentWork.Step step = this.sent.add("主控台", chunks(level, from, to, true), () -> true, () -> this.done.add(command));
        this.sent.start(step, () -> this.loaded.add(command));
        return step;
    }

    private void set(final Object level, final int chunk, final String command) {
        final SentWork.Step step = this.sent.add("主控台", chunks(level, chunk, chunk, false), () -> true, () -> this.done.add(command));
        this.sent.start(step, () -> this.region.add(step));
    }

    @Test
    void 範圍重疊時等前面的載入完成才交出後面的() {
        final Runnable fill = this.load("世界", 0, 4, "fill");
        assertTrue(this.sent.mustFollow("主控台", chunks("世界", 4, 4, false)));
        assertFalse(this.sent.mustFollow("主控台", chunks("世界", 5, 5, false)));
        assertFalse(this.sent.mustFollow("主控台", chunks("別的世界", 4, 4, false)));
        assertFalse(this.sent.mustFollow("玩家", chunks("世界", 4, 4, false)));
        this.set("世界", 4, "setblock");
        this.set("世界", 5, "旁邊的 setblock");
        this.set("別的世界", 4, "別的世界的 setblock");
        this.tickRegion();
        assertEquals(List.of("旁邊的 setblock", "別的世界的 setblock"), this.done);
        fill.run();
        this.tickRegion();
        assertEquals(List.of("旁邊的 setblock", "別的世界的 setblock", "fill", "setblock"), this.done);
        assertTrue(this.sent.isEmpty());
    }

    @Test
    void 後面的要載入區塊時也等前面的做完() {
        this.set("世界", 1, "setblock");
        final Runnable first = this.load("世界", 0, 4, "fill 一");
        final Runnable second = this.load("世界", 3, 8, "fill 二");
        assertEquals(List.of(), this.loaded);
        this.tickRegion();
        assertEquals(List.of("fill 一"), this.loaded);
        first.run();
        assertEquals(List.of("fill 一", "fill 二"), this.loaded);
        second.run();
        assertEquals(List.of("setblock", "fill 一", "fill 二"), this.done);
    }

    @Test
    void 前面不只一個時全部做完才交出() {
        final Runnable slow = this.load("世界", 0, 4, "慢的 fill");
        final Runnable fast = this.load("世界", 6, 9, "快的 fill");
        final Runnable both = this.load("世界", 4, 6, "中間的 fill");
        fast.run();
        assertEquals(List.of("慢的 fill", "快的 fill"), this.loaded);
        slow.run();
        assertEquals(List.of("慢的 fill", "快的 fill", "中間的 fill"), this.loaded);
        both.run();
        assertTrue(this.sent.isEmpty());
    }

    @Test
    void 當場做完的指令不等區塊載入() {
        final Runnable fill = this.load("世界", 0, 4, "fill");
        this.set("世界", 4, "setblock");
        this.exclusive("主控台", "clone");
        fill.run();
        this.tickRegion();
        assertEquals(List.of("fill", "setblock", "clone"), this.done);
    }

    @Test
    void 取消之後後面的照樣交出() {
        final SentWork.Step fill = this.sent.add("主控台", chunks("世界", 0, 4, true), () -> true, () -> this.done.add("fill"));
        this.set("世界", 4, "setblock");
        assertTrue(fill.drop());
        this.tickRegion();
        assertEquals(List.of("setblock"), this.done);
    }

    @Test
    void 同一個對象前面的留下時後面的也留下() {
        final Object target = new Object();
        this.region.add(this.sent.add("主控台", SentWork.Place.of(target), () -> {
            throw conflict();
        }, () -> this.done.add("xp set")));
        this.region.add(this.sent.add("主控台", SentWork.Place.of(target), () -> true, () -> this.done.add("xp add")));
        this.send("主控台", "別人的 give");
        this.exclusive("主控台", "loot");
        this.tickRegion();
        assertEquals(List.of("別人的 give", "loot", "xp set", "xp add"), this.done);
    }

    @Test
    void 世界卸載之後不再留著() {
        this.load("世界", 0, 4, "fill 一");
        this.load("世界", 0, 4, "fill 二");
        this.set("世界", 4, "setblock");
        this.set("別的世界", 4, "別的世界的 setblock");
        this.sent.forget("世界"::equals);
        assertEquals(List.of("fill 一"), this.loaded); // 後面的沒有交給已經關閉的世界
        assertEquals(1, this.region.size());
        this.exclusive("主控台", "loot");
        this.tickRegion();
        assertEquals(List.of("別的世界的 setblock", "loot"), this.done);
        assertTrue(this.sent.isEmpty());
        assertFalse(this.sent.mustFollow("主控台", chunks("世界", 4, 4, false)));
    }

    @Test
    void 獨占下依序做完時不再交給區域() {
        this.load("世界", 0, 4, "fill 一");
        this.load("世界", 0, 4, "fill 二");
        this.set("世界", 4, "setblock");
        this.exclusive("主控台", "clone");
        assertEquals(List.of("fill 一", "fill 二", "setblock", "clone"), this.done);
        assertEquals(List.of("fill 一"), this.loaded);
        assertTrue(this.region.isEmpty());
    }

    /** 前面的一做完，後面的當場就做完；一層一層呼叫的話會用完堆疊。 */
    @Test
    void 很多個連在一起時依序做完() {
        final SentWork.Step first = this.sent.add("主控台", chunks("世界", 0, 0, true), () -> true, () -> this.done.add("0"));
        final List<String> expected = new ArrayList<>(List.of("0"));
        for (int i = 1; i < 20_000; ++i) {
            final String command = Integer.toString(i);
            expected.add(command);
            final SentWork.Step step = this.sent.add("主控台", chunks("世界", 0, 0, true), () -> true, () -> this.done.add(command));
            this.sent.start(step, step);
        }
        first.run();
        assertEquals(expected, this.done);
        assertTrue(this.sent.isEmpty());
    }

    @Test
    void 接在後面的出錯時其他的照樣交出() {
        final SentWork.Step fill = this.sent.add("主控台", chunks("世界", 0, 4, true), () -> true, () -> this.done.add("fill"));
        final SentWork.Step broken = this.sent.add("主控台", chunks("世界", 1, 1, false), () -> true, () -> {
            throw new IllegalStateException("測試");
        });
        this.sent.start(broken, broken);
        this.set("世界", 4, "setblock");
        assertDoesNotThrow(() -> fill.run());
        this.tickRegion();
        assertEquals(List.of("fill", "setblock"), this.done);
    }

    @Test
    void 接在後面的無法繼續時其他的仍然交出() {
        final SentWork.Step fill = this.sent.add("主控台", chunks("世界", 0, 4, true), () -> true, () -> this.done.add("fill"));
        final SentWork.Step broken = this.sent.add("主控台", chunks("世界", 1, 1, false), () -> true, () -> {
            throw new NoClassDefFoundError("測試");
        });
        this.sent.start(broken, broken);
        this.set("世界", 4, "setblock");
        assertThrows(NoClassDefFoundError.class, () -> fill.run());
        this.tickRegion();
        assertEquals(List.of("fill", "setblock"), this.done);
        assertTrue(this.sent.isEmpty());
    }

    /** 每一個都和前面全部的比較時，這麼多會花好幾分鐘。 */
    @Test
    void 載入期間接著輸入非常多指令() {
        final Runnable fill = this.load("世界", 0, 4, "fill");
        final List<String> expected = new ArrayList<>(List.of("fill"));
        for (int i = 0; i < 200_000; ++i) {
            final String command = "setblock " + i;
            expected.add(command);
            this.set("世界", i % 5, command);
        }
        fill.run();
        this.tickRegion();
        assertEquals(expected, this.done);
        assertTrue(this.sent.isEmpty());
    }

    @Test
    void 區域和後面的指令同時要做時只做一次() throws InterruptedException {
        final int rounds = 20_000;
        final AtomicInteger[] counts = new AtomicInteger[rounds];
        final SentWork.Step[] steps = new SentWork.Step[rounds];
        for (int i = 0; i < rounds; ++i) {
            final AtomicInteger count = counts[i] = new AtomicInteger();
            steps[i] = this.sent.add("來源" + i % 8, SentWork.Place.of(i), () -> true, count::incrementAndGet);
        }
        final CountDownLatch start = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; ++t) {
            final int offset = t;
            threads.add(Thread.ofPlatform().start(() -> {
                await(start);
                for (int i = offset % 2 == 0 ? 0 : rounds - 1; i >= 0 && i < rounds; i += offset % 2 == 0 ? 1 : -1) {
                    steps[i].run();
                }
            }));
            threads.add(Thread.ofPlatform().start(() -> {
                await(start);
                for (int i = 0; i < 8; ++i) {
                    this.sent.finish("來源" + (i + offset) % 8);
                }
            }));
        }
        start.countDown();
        for (final Thread thread : threads) {
            thread.join();
        }
        for (final AtomicInteger count : counts) {
            assertEquals(1, count.get());
        }
        assertTrue(this.sent.isEmpty());
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
