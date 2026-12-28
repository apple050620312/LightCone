package lightcone.plugin;

import com.destroystokyo.paper.event.server.ServerExceptionEvent;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import lightcone.config.LightConeConfig;
import lightcone.config.TestGlobals;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.event.Cancellable;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 外掛在事件裡做的事又觸發同一個事件。 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NestedEventsTest {

    /** 外掛做的事觸發的事件。 */
    public static final class Changed extends Event implements Cancellable {

        private static final HandlerList HANDLERS = new HandlerList();
        private boolean cancelled;

        @Override
        public boolean isCancelled() {
            return this.cancelled;
        }

        @Override
        public void setCancelled(final boolean cancel) {
            this.cancelled = cancel;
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

    private final List<LogRecord> logged = new ArrayList<>();
    private Object serverBefore;
    private Plugin plugin;
    private Object manager;
    private Method callEvent;
    private int calls;
    private int deepest;
    private int overflows;
    private int reports;

    @BeforeEach
    void prepare() throws Exception {
        TestGlobals.prepare();
        final PluginDescriptionFile meta = new PluginDescriptionFile("Loop", "1.0", "x.Main");
        this.plugin = (Plugin)Proxy.newProxyInstance(NestedEventsTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "isEnabled" -> true;
                case "getName" -> "甲";
                case "getPluginMeta", "getDescription" -> meta;
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { NestedEventsTest.this.logged.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        final Server server = (Server)Proxy.newProxyInstance(NestedEventsTest.class.getClassLoader(), new Class<?>[] {Server.class}, (proxy, method, args) ->
            switch (method.getName()) {
                case "isPrimaryThread" -> true;
                case "isStopping" -> false;
                case "getLogger" -> logger;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        this.serverBefore = bukkitServer(server); // 回報錯誤的事件會問這裡
        final Class<?> type = Class.forName("io.papermc.paper.plugin.manager.PaperEventManager");
        final Constructor<?> constructor = type.getDeclaredConstructor(Server.class);
        constructor.setAccessible(true);
        this.manager = constructor.newInstance(server);
        this.callEvent = type.getDeclaredMethod("callEvent", Event.class);
        this.callEvent.setAccessible(true);
        ServerExceptionEvent.getHandlerList().register(this.listener(event -> ++this.reports));
    }

    private static Object bukkitServer(final Object server) throws ReflectiveOperationException {
        final Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        final Object before = field.get(null);
        field.set(null, server);
        return before;
    }

    @AfterEach
    void restore() throws Exception {
        bukkitServer(this.serverBefore);
        Changed.HANDLERS.unregister(this.plugin);
        ServerExceptionEvent.getHandlerList().unregister(this.plugin);
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    private RegisteredListener listener(final java.util.function.Consumer<Event> body) {
        return new RegisteredListener(new Listener() {}, (listener, event) -> body.accept(event), EventPriority.NORMAL, this.plugin, false);
    }

    private void call(final Event event) {
        try {
            this.callEvent.invoke(this.manager, event);
        } catch (final ReflectiveOperationException e) {
            if (e.getCause() instanceof final Error error) {
                throw error;
            }
            throw new AssertionError(e);
        }
    }

    /** 每次通知都再觸發一次。 */
    private void repeat(final int limit) {
        Changed.HANDLERS.register(this.listener(event -> {
            this.deepest = Math.max(this.deepest, PluginContext.current().events);
            if (++this.calls >= limit) {
                return;
            }
            try {
                this.call(new Changed());
            } catch (final StackOverflowError e) {
                ++this.overflows;
                throw e;
            }
        }));
    }

    @Test
    void 一直重複時在堆疊用完之前停下來() throws Exception {
        this.repeat(Integer.MAX_VALUE);
        StackRoomTest.onTickThread(() -> {
            for (int round = 1; round <= 5; ++round) {
                this.calls = 0;
                this.call(new Changed());
                assertTrue(this.calls > 100, "只跑了 " + this.calls + " 次");
                assertEquals(0, this.overflows); // 外掛和核心都沒有遇到堆疊用完
                assertEquals(round, this.logged.size()); // 只有最裡面那一層沒有通知
                assertEquals(round, this.reports); // 監聽錯誤的外掛仍然收得到
                assertEquals(0, PluginContext.current().events);
            }
        });
        final LogRecord record = this.logged.getFirst();
        assertEquals("Could not pass event Changed to Loop v1.0", record.getMessage());
        assertTrue(record.getThrown() instanceof StackOverflowError);
        assertTrue(record.getThrown().getStackTrace().length <= 100);
    }

    @Test
    void 有盡頭的重複不受影響() throws Exception {
        this.repeat(60);
        StackRoomTest.onTickThread(() -> this.call(new Changed()));
        assertEquals(60, this.calls);
        assertEquals(60, this.deepest);
        assertEquals(List.of(), this.logged);
    }

    /** 已經疊了 {@code nested} 層，離堆疊用完約 60 KB 時會不會通知外掛。 */
    private static int nearTheEnd(final int nested) throws Exception {
        final int[] result = new int[1];
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            context.events = nested;
            StackRoomTest.dig(StackRoomTest.deepest() - 4_000, () -> result[0] = NestedEvents.enter(new Changed()));
        });
        return result[0];
    }

    @Test
    void 剩下不多時只擋下疊了很多層的() throws Exception {
        assertEquals(-1, nearTheEnd(NestedEvents.UNCHECKED));
        assertEquals(NestedEvents.UNCHECKED - 1, nearTheEnd(NestedEvents.UNCHECKED - 1));
    }

    @Test
    void 關閉時不管剩下多少都通知() throws Exception {
        LightConeConfig.load(Files.writeString(this.dir.resolve("lightcone.yml"), "crash-protection:\n  stop-endless-events: false\n"));
        assertEquals(1000, nearTheEnd(1000));
    }

    /** 事件已經取消時，只有不管取消的外掛才會收到，沒有收到也只記錄這些。 */
    @Test
    void 本來就不會收到的外掛不算沒有通知() throws Exception {
        Changed.HANDLERS.register(this.listener(event -> ++this.calls));
        Changed.HANDLERS.register(new RegisteredListener(new Listener() {}, (listener, event) -> ++this.calls, EventPriority.HIGH, this.plugin, true));
        for (final boolean cancelled : new boolean[] {true, false}) {
            this.logged.clear();
            StackRoomTest.onTickThread(() -> {
                PluginContext.current().events = NestedEvents.UNCHECKED;
                StackRoomTest.whenShort(200, () -> {
                    final Changed event = new Changed();
                    event.setCancelled(cancelled);
                    this.call(event);
                });
            });
            assertEquals(cancelled ? 1 : 2, this.logged.size());
            assertEquals(0, this.calls);
        }
    }

    @Test
    void 離開時設回原本的層數() throws Exception {
        StackRoomTest.onTickThread(() -> {
            final PluginContext context = PluginContext.current();
            assertEquals(0, NestedEvents.enter(new Changed()));
            context.events = 7; // 裡面有幾層因為堆疊用完沒有減到
            NestedEvents.exit(0);
            assertEquals(0, context.events);
        });
    }

    @Test
    void 區域開始執行時從零算起() throws Exception {
        StackRoomTest.active(true);
        try {
            StackRoomTest.onTickThread(NestedEventsTest::startRegion);
        } finally {
            StackRoomTest.active(false);
        }
    }

    private static void startRegion() {
        final PluginContext context = PluginContext.current();
        context.events = 7;
        assertTrue(RegionAccess.beginRegion(null, new Object()));
        try {
            assertEquals(0, context.events);
        } finally {
            RegionAccess.endRegion();
        }
    }

    @Test
    void 不是執行區域的執行緒不計算() throws Exception {
        assertEquals(0, NestedEvents.enter(new Changed()));
        NestedEvents.exit(0);
    }
}
