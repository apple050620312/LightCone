package lightcone.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import lightcone.config.LightConeConfig;
import lightcone.config.TestGlobals;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 一個事件依序通知好幾個外掛：每個監聽者執行時的狀態、結束後有沒有還原，以及時間算在誰身上。 */
class ListenerTurnsTest {

    private static final String FIRST = "輪流甲";
    private static final String SECOND = "輪流乙";
    private static final String THIRD = "輪流丙";
    /** 標示支援區域執行緒，不排隊。 */
    private static final String NATIVE = "輪流原生";

    private interface Body {
        void run(Step event) throws Exception;
    }

    private interface Work {
        void run() throws Exception;
    }

    public static final class Step extends Event {

        private static final HandlerList HANDLERS = new HandlerList();
        private final int level;

        Step(final int level) {
            this.level = level;
        }

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }

        public static HandlerList getHandlerList() {
            return HANDLERS;
        }
    }

    @TempDir
    Path dir;

    private final List<String> seen = new ArrayList<>();
    private final List<LogRecord> logged = new ArrayList<>();
    private Object serverBefore;
    private Object manager;
    private Method callEvent;

    @BeforeEach
    void prepare() throws Exception {
        TestGlobals.prepare();
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { ListenerTurnsTest.this.logged.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        final Server server = (Server)Proxy.newProxyInstance(ListenerTurnsTest.class.getClassLoader(), new Class<?>[] {Server.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "isPrimaryThread" -> true;
                case "isStopping" -> false;
                case "getLogger" -> logger;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        final Field current = field(Bukkit.class, "server");
        this.serverBefore = current.get(null);
        current.set(null, server);
        final Class<?> type = Class.forName("io.papermc.paper.plugin.manager.PaperEventManager");
        final Constructor<?> constructor = type.getDeclaredConstructor(Server.class);
        constructor.setAccessible(true);
        this.manager = constructor.newInstance(server);
        this.callEvent = type.getDeclaredMethod("callEvent", Event.class);
        this.callEvent.setAccessible(true);
        queued().addAll(List.of(FIRST, SECOND, THIRD));
        active(true);
        warnings().clear();
    }

    @AfterEach
    void restore() throws Exception {
        field(Bukkit.class, "server").set(null, this.serverBefore);
        Step.HANDLERS.unregisterAll();
        queued().removeAll(List.of(FIRST, SECOND, THIRD));
        active(false);
        warnings().clear();
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private static Field field(final Class<?> type, final String name) throws ReflectiveOperationException {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void active(final boolean value) throws ReflectiveOperationException {
        field(PluginTiers.class, "active").setBoolean(null, value);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> queued() throws ReflectiveOperationException {
        return (Set<String>)field(PluginTiers.class, "QUEUED").get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> warnings() throws ReflectiveOperationException {
        return (Map<String, Long>)field(PluginCalls.class, "LAST_WARNING").get(null);
    }

    private void listen(final String plugin, final Body body) {
        final PluginDescriptionFile meta = new PluginDescriptionFile("Turns", "1.0", "x.Main");
        final Plugin owner = (Plugin)Proxy.newProxyInstance(ListenerTurnsTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "isEnabled" -> true;
                case "getName" -> plugin;
                case "getPluginMeta", "getDescription" -> meta;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
        Step.HANDLERS.register(new RegisteredListener(new Listener() {}, (listener, event) -> {
            try {
                body.run((Step)event);
            } catch (final Exception e) {
                throw new org.bukkit.event.EventException(e);
            }
        }, EventPriority.NORMAL, owner, false));
    }

    private void call(final Step event) throws Exception {
        this.callEvent.invoke(this.manager, event);
    }

    /** 在一個工作單位裡執行，結束後不可以留下任何權利。 */
    private static void inUnit(final Work body) throws Exception {
        StackRoomTest.onTickThread(() -> {
            RegionAccess.beginRegion(null, new Object());
            try {
                body.run();
                final PluginContext context = PluginContext.current();
                assertEquals(0, context.depth);
                assertEquals(0, context.mode);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            } finally {
                RegionAccess.safepoint();
                assertFalse(PluginCalls.GATE.hasToken());
                RegionAccess.endRegion();
            }
        });
    }

    /** 記下現在是誰、第幾層、能不能存取其他區域。 */
    private void note() {
        final PluginContext context = PluginContext.current();
        this.seen.add(context.plugin + " " + context.depth + (PluginContext.inPluginCode() ? "" : " 不算在排隊的外掛裡"));
    }

    @Test
    void 每個監聽者都看到自己的狀態() throws Exception {
        this.listen(FIRST, event -> this.note());
        this.listen(NATIVE, event -> this.note());
        this.listen(SECOND, event -> this.note());
        this.listen(FIRST, event -> this.note());
        this.listen(THIRD, event -> this.note());
        inUnit(() -> {
            this.call(new Step(0));
            assertFalse(PluginCalls.GATE.hasToken(), "沒有保留時，事件結束就要歸還");
        });
        assertEquals(List.of(FIRST + " 1", FIRST + " 1 不算在排隊的外掛裡", SECOND + " 2", FIRST + " 1", THIRD + " 2"), this.seen);
        assertEquals(List.of(), this.logged);
    }

    /** 標示支援的監聽者能不能停下來讓別人先走，看的是堆疊上有沒有排隊的外掛；監聽者之間換手時不上鎖，也要照樣設定和換回來。 */
    @Test
    void 換手之後記得堆疊上有沒有排隊的外掛() throws Exception {
        final List<String> modes = new ArrayList<>();
        final Body note = event -> modes.add(event.level + (PluginContext.current().isSuspended() ? " 原生" : "") + (PluginContext.current().runsQueuedCode() ? " 排隊" : ""));
        this.listen(FIRST, note);
        this.listen(NATIVE, note);
        this.listen(SECOND, event -> {
            note.run(event);
            if (event.level == 0) {
                this.call(new Step(1));
                note.run(event);
            }
        });
        this.listen(NATIVE, note);
        inUnit(() -> {
            this.call(new Step(0));
            assertEquals(0, PluginContext.current().mode);
        });
        assertEquals(List.of("0 排隊", "0 原生", "0 排隊", "1 排隊", "1 原生 排隊", "1 排隊", "1 原生 排隊", "0 排隊", "0 原生"), modes);
    }

    /** 監聽者之間換手時不上鎖，丟出例外也要換回來。 */
    @Test
    void 換手之後的外掛丟出例外時也要換回來() throws Exception {
        final List<Boolean> queued = new ArrayList<>();
        this.listen(FIRST, event -> {});
        this.listen(SECOND, event -> {
            throw new IllegalStateException("測試");
        });
        this.listen(NATIVE, event -> queued.add(PluginContext.current().runsQueuedCode()));
        inUnit(() -> this.call(new Step(0)));
        assertEquals(List.of(false), queued);
    }

    /** 監聽者觸發同一種事件：裡面那一次結束後，外面要接著算在原本的外掛身上。 */
    @Test
    void 監聽者裡的事件結束後回到原本的外掛() throws Exception {
        for (final String plugin : List.of(FIRST, SECOND, THIRD)) {
            this.listen(plugin, event -> {
                if (event.level < 2) {
                    this.call(new Step(event.level + 1));
                }
                if (event.level == 0) {
                    this.note();
                }
            });
        }
        final Map<String, GateStats.Snapshot> before = PluginCalls.stats();
        inUnit(() -> this.call(new Step(0)));
        assertEquals(List.of(FIRST + " 1", SECOND + " 2", THIRD + " 2"), this.seen);
        assertEquals(List.of(), this.logged);
        // 每次事件都由第一個外掛代表，它自己的監聽者不另外計算；一共 1＋3＋9 次事件
        for (final String plugin : List.of(FIRST, SECOND, THIRD)) {
            assertEquals(13, PluginCalls.stats().get(plugin).calls() - calls(before, plugin), plugin);
        }
    }

    private static long calls(final Map<String, GateStats.Snapshot> stats, final String plugin) {
        final GateStats.Snapshot snapshot = stats.get(plugin);
        return snapshot == null ? 0L : snapshot.calls();
    }

    @Test
    void 監聽者丟出例外之後下一個照常執行() throws Exception {
        this.listen(FIRST, event -> { throw new IllegalStateException("甲"); });
        this.listen(SECOND, event -> { throw new IllegalStateException("乙"); });
        this.listen(NATIVE, event -> { throw new IllegalStateException("原生"); });
        this.listen(THIRD, event -> this.note());
        inUnit(() -> this.call(new Step(0)));
        assertEquals(List.of(THIRD + " 2"), this.seen);
        assertEquals(3, this.logged.size());
    }

    /** 一個外掛很慢時只警告它自己，不可以連第一個監聽的外掛一起警告；統計的時間也一樣。 */
    @Test
    void 很慢的時間只算在那一個外掛身上() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  slow-warning-millis: 40\n"));
        final long[] times = new long[1];
        this.listen(FIRST, event -> {});
        this.listen(SECOND, event -> {
            final long start = System.nanoTime();
            Thread.sleep(60L);
            times[0] = System.nanoTime() - start;
        });
        this.listen(THIRD, event -> {});
        final Map<String, GateStats.Snapshot> before = PluginCalls.stats();
        inUnit(() -> {
            PluginCalls.GATE.keepToken("動作");
            this.call(new Step(0));
        });
        assertEquals(Set.of(SECOND), warnings().keySet());
        final Map<String, GateStats.Snapshot> after = PluginCalls.stats();
        final long slow = after.get(SECOND).runNanos() - (before.containsKey(SECOND) ? before.get(SECOND).runNanos() : 0L);
        assertTrue(slow >= times[0], () -> slow + " 奈秒");
        for (final String plugin : List.of(FIRST, THIRD)) {
            final long used = after.get(plugin).runNanos() - (before.containsKey(plugin) ? before.get(plugin).runNanos() : 0L);
            assertTrue(used < 40_000_000L, () -> plugin + " " + used + " 奈秒");
        }
    }

    /** 標示支援的外掛夾在中間時，它用掉的時間不可以算在下一個排隊的外掛身上。 */
    @Test
    void 夾在中間的外掛用掉的時間不算在下一個身上() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  slow-warning-millis: 40\n"));
        this.listen(FIRST, event -> {});
        this.listen(SECOND, event -> {});
        this.listen(NATIVE, event -> Thread.sleep(60L));
        this.listen(THIRD, event -> {});
        final long before = runNanos(THIRD);
        inUnit(() -> this.call(new Step(0)));
        final long used = runNanos(THIRD) - before;
        assertTrue(used < 40_000_000L, () -> used + " 奈秒");
        assertFalse(warnings().containsKey(THIRD));
    }

    private static long runNanos(final String plugin) {
        final GateStats.Snapshot stats = PluginCalls.stats().get(plugin);
        return stats == null ? 0L : stats.runNanos();
    }

    /** 標示支援的外掛很慢時要說是它，不是這個事件的第一個排隊外掛；它前後、自己觸發的事件裡都一樣。 */
    @Test
    void 標示支援的外掛很慢時算在它自己身上() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  slow-warning-millis: 40\n"));
        final boolean[] inner = {false};
        this.listen(FIRST, event -> {});
        this.listen(NATIVE, event -> {
            if (event.level == 0) {
                Thread.sleep(60L);
                if (inner[0]) this.call(new Step(1));
                Thread.sleep(60L);
            }
        });
        this.listen(FIRST, event -> {});
        for (final boolean nested : new boolean[] {false, true}) {
            inner[0] = nested;
            warnings().clear();
            final long first = runNanos(FIRST), slow = runNanos(NATIVE);
            inUnit(() -> this.call(new Step(0)));
            assertEquals(Set.of(NATIVE), warnings().keySet());
            final long wrong = runNanos(FIRST) - first, right = runNanos(NATIVE) - slow;
            assertTrue(wrong < 40_000_000L, () -> "第一個外掛 " + wrong + " 奈秒");
            assertTrue(right >= 110_000_000L, () -> "標示支援的外掛 " + right + " 奈秒");
        }
        assertEquals(List.of(), this.logged);
    }

    @Test
    void 標示支援的外掛丟出例外之後時間照樣算回來() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  slow-warning-millis: 40\n"));
        this.listen(FIRST, event -> {});
        this.listen(NATIVE, event -> { throw new IllegalStateException("原生"); });
        this.listen(FIRST, event -> Thread.sleep(60L));
        final long before = runNanos(FIRST);
        inUnit(() -> this.call(new Step(0)));
        assertEquals(Set.of(FIRST), warnings().keySet());
        assertTrue(runNanos(FIRST) - before >= 55_000_000L);
    }

    /** 第一個外掛自己很慢時仍然要警告，即使後面還有別的外掛。 */
    @Test
    void 第一個外掛自己很慢時照樣警告() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "plugins:\n  slow-warning-millis: 40\n"));
        this.listen(FIRST, event -> Thread.sleep(60L));
        this.listen(SECOND, event -> {});
        inUnit(() -> this.call(new Step(0)));
        assertEquals(Set.of(FIRST), warnings().keySet());
    }

    /** 監聽者裡重新確認過區域的話，結束後要讓外層重新問一次；沒有的話，外層確認過的繼續有效。 */
    @Test
    void 監聽者沒有重新確認時外層的確認繼續有效() throws Exception {
        this.listen(FIRST, event -> {});
        this.listen(SECOND, event -> {
            if (event.level == 1) {
                PluginContext.current().confirmedEra = 9L;
            }
        });
        inUnit(() -> {
            final PluginContext context = PluginContext.current();
            context.confirmedEra = 7L;
            this.call(new Step(0));
            assertEquals(7L, context.confirmedEra);
            this.call(new Step(1));
            assertEquals(0L, context.confirmedEra);
        });
    }
}
