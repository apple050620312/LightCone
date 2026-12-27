package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import lightcone.config.LightConeConfig;
import net.minecraft.commands.CommandSourceStack;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.RegisteredListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 存取過別的區域之後，只有那一個入口要先取得權杖，而且一陣子沒有再存取就忘記。 */
class BorrowEntranceTest {

    private static final long MINUTE = TimeUnit.MINUTES.toNanos(1L);

    /** 測試裡的時間，由測試自己往前調。 */
    private final AtomicLong time = new AtomicLong(1L);

    @TempDir
    Path dir;
    private boolean crosses = true;
    /** 每次執行時先看一下。 */
    private Runnable watch = () -> {};
    private final BooleanSupplier act = () -> {
        this.watch.run();
        return this.crosses && cross();
    };
    private final List<Plugin> plugins = new ArrayList<>();

    /** 擁有權檢查沒有通過。取得過之後，同一個工作單位裡的存取都成立。 */
    private static boolean cross() {
        return NativeAccess.claim(() -> PluginContext.current().lent);
    }

    // ───── 由外掛的類別載入器載入 ─────

    public abstract static class Job implements Runnable, EventExecutor, Listener {
        private final BooleanSupplier act;
        protected Job(final BooleanSupplier act) { this.act = act; }
        @Override public void run() { this.act.getAsBoolean(); }
        @Override public void execute(final Listener listener, final Event event) { this.act.getAsBoolean(); }
    }

    /** 存取寫在共用的父類別裡，記下的是實際的類別。 */
    public static final class First extends Job { public First(final BooleanSupplier act) { super(act); } }

    public static final class Second extends Job { public Second(final BooleanSupplier act) { super(act); } }

    /** 外掛通常把所有工作都交給同一個排程類別，再由它的 lambda 執行真正的工作。 */
    public static final class Scheduler implements java.util.function.Function<Runnable, Consumer<Object>> {
        @Override public Consumer<Object> apply(final Runnable run) { return task -> run.run(); }
    }

    /** 真正的工作放在另一個物件的欄位裡，lambda 只帶著那個物件。 */
    public static final class Repeating implements java.util.function.Function<Runnable, Consumer<Object>> {
        private Runnable backing;
        private int ran;
        @Override public Consumer<Object> apply(final Runnable run) {
            final Repeating task = new Repeating();
            task.backing = run;
            return task::tick;
        }
        private void tick(final Object scheduled) { this.ran++; this.backing.run(); }
    }

    /** 執行前先清掉自己的欄位，避免重複執行，也讓垃圾回收早一點。 */
    public static final class Once implements java.util.function.Function<Runnable, Consumer<Object>> {
        private Runnable backing;
        @Override public Consumer<Object> apply(final Runnable run) {
            final Once task = new Once();
            task.backing = run;
            return task::tick;
        }
        private void tick(final Object scheduled) {
            final Runnable run = this.backing;
            this.backing = null;
            run.run();
        }
    }

    private abstract static class Loader extends ClassLoader implements ConfiguredPluginClassLoader {
        Loader(final ClassLoader parent) { super(parent); }
    }

    private static ClassLoader loader(final String plugin) throws Exception {
        final PluginDescriptionFile meta = new PluginDescriptionFile(plugin, "1", "x.Main");
        final String mine = BorrowEntranceTest.class.getName() + "$";
        return new Loader(BorrowEntranceTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String wanted, final boolean resolve) throws ClassNotFoundException {
                if (!wanted.startsWith(mine)) {
                    return super.loadClass(wanted, resolve);
                }
                final Class<?> loaded = this.findLoadedClass(wanted);
                if (loaded != null) {
                    return loaded;
                }
                try (InputStream in = this.getParent().getResourceAsStream(wanted.replace('.', '/') + ".class")) {
                    final byte[] code = in.readAllBytes();
                    return this.defineClass(wanted, code, 0, code.length);
                } catch (final java.io.IOException e) {
                    throw new ClassNotFoundException(wanted, e);
                }
            }

            @Override public io.papermc.paper.plugin.configuration.PluginMeta getConfiguration() { return meta; }
            @Override public Class<?> loadClass(final String wanted, final boolean resolve, final boolean global, final boolean libraries) throws ClassNotFoundException { return this.loadClass(wanted, resolve); }
            @Override public void init(final org.bukkit.plugin.java.JavaPlugin plugin) {}
            @Override public org.bukkit.plugin.java.JavaPlugin getPlugin() { return null; }
            @Override public io.papermc.paper.plugin.provider.classloader.PluginClassLoaderGroup getGroup() { return null; }
            @Override public void close() {}
        };
    }

    private Runnable job(final ClassLoader loader, final Class<?> type) throws Exception {
        return (Runnable)loader.loadClass(type.getName()).getConstructor(BooleanSupplier.class).newInstance(this.act);
    }

    @SuppressWarnings("unchecked")
    private static Consumer<Object> wrap(final ClassLoader loader, final Class<?> scheduler, final Runnable run) throws Exception {
        return ((java.util.function.Function<Runnable, Consumer<Object>>)loader.loadClass(scheduler.getName()).getConstructor().newInstance()).apply(run);
    }

    // ───── 外掛與核心的呼叫 ─────

    private final AtomicBoolean enabled = new AtomicBoolean(true);

    private Plugin owner(final String name) throws Exception {
        final PluginDescriptionFile meta = new PluginDescriptionFile(name, "1", "x.Main");
        final Plugin plugin = (Plugin)Proxy.newProxyInstance(BorrowEntranceTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getName", "toString" -> name;
            case "getPluginMeta", "getDescription" -> meta;
            case "isEnabled" -> this.enabled.get();
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new UnsupportedOperationException(method.getName());
        });
        this.plugins.add(plugin);
        return plugin;
    }

    /**
     * 和排程器一樣執行一次工作。
     *
     * @return 開始執行時有沒有權杖
     */
    @SuppressWarnings("unchecked")
    private static boolean runs(final Plugin plugin, final Object run) {
        RegionAccess.safepoint();
        assertFalse(PluginCalls.GATE.hasToken());
        NativeAccess.beforeTask(plugin, run);
        final boolean held = PluginCalls.GATE.hasToken();
        final int before = NativeAccess.claims();
        if (run instanceof final Runnable runnable) {
            runnable.run();
        } else {
            ((Consumer<Object>)run).accept(null);
        }
        NativeAccess.afterTask(plugin, run, before);
        return held;
    }

    public static final class Something extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        @Override public HandlerList getHandlers() { return HANDLERS; }
    }

    private static final ActionHold.Events EVENTS = ActionHold.events(Something.HANDLERS);

    private static RegisteredListener listener(final Plugin plugin, final Runnable handler) {
        return new RegisteredListener((Listener)handler, (EventExecutor)handler, EventPriority.NORMAL, plugin, false);
    }

    private static void fire(final RegisteredListener... listeners) throws Exception {
        int before = NativeAccess.claims();
        for (final RegisteredListener listener : listeners) {
            listener.callEvent(new Something());
            before = NativeAccess.afterListener(listener, before);
        }
    }

    private interface Body {
        void run() throws Exception;
    }

    private static TickThread thread(final Object region, final Body body, final AtomicReference<Throwable> failure) {
        final TickThread thread = new TickThread(() -> {
            RegionAccess.beginRegion(null, region);
            try {
                body.run();
            } catch (final Throwable thrown) {
                failure.compareAndSet(null, thrown);
            } finally {
                RegionAccess.releaseBorrowed();
                RegionAccess.endRegion();
            }
        }, region.toString());
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void join(final Thread thread, final AtomicReference<Throwable> failure) throws Exception {
        thread.join(30_000L);
        assertFalse(thread.isAlive(), () -> thread.getName() + " 沒有結束：" + List.of(thread.getStackTrace()));
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private static void inUnit(final Body body) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        join(thread("測試", body, failure), failure);
    }

    private void configure(final boolean borrow) throws Exception {
        final Path file = this.dir.resolve(borrow + ".yml");
        Files.writeString(file, "plugins:\n  borrow-regions: " + borrow + "\n");
        LightConeConfig.load(file);
    }

    /** 協調器已經啟用，而且沒有排隊的外掛。 */
    private static void active(final boolean value) throws Exception {
        for (final String name : new String[] {"active", "commandsOnly"}) {
            final var field = PluginTiers.class.getDeclaredField(name);
            field.setAccessible(true);
            field.setBoolean(null, value);
        }
    }

    @BeforeEach
    void start() throws Exception {
        Entrance.clock = this.time::get;
        this.configure(true);
        active(true);
    }

    @AfterEach
    void stop() throws Exception {
        Entrance.clock = System::nanoTime;
        for (final Plugin plugin : this.plugins) {
            NativeAccess.forget(plugin);
        }
        Something.HANDLERS.unregisterAll();
        active(false);
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    // ───── 只影響那一個入口 ─────

    @Test
    void 同一個外掛的其他工作不受影響() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        final Runnable first = this.job(loader, First.class);
        final Runnable second = this.job(loader, Second.class);
        inUnit(() -> {
            assertFalse(runs(plugin, first)); // 還沒試過
            this.crosses = false;
            assertFalse(runs(plugin, second)); // 只有父類別相同
            assertTrue(runs(plugin, first));
            assertTrue(runs(plugin, this.job(loader, First.class))); // 同一種工作的另一個物件
        });
    }

    @Test
    void 外掛的排程類別包住的工作各自計算() throws Exception {
        for (final Class<?> scheduler : List.of(Scheduler.class, Repeating.class)) {
            final ClassLoader loader = loader("Native");
            final Plugin plugin = this.owner("Native");
            final Consumer<Object> first = wrap(loader, scheduler, this.job(loader, First.class));
            final Consumer<Object> second = wrap(loader, scheduler, this.job(loader, Second.class));
            this.crosses = true;
            inUnit(() -> {
                assertFalse(runs(plugin, first));
                this.crosses = false;
                assertFalse(runs(plugin, second), scheduler.getSimpleName());
                assertTrue(runs(plugin, first), scheduler.getSimpleName());
            });
        }
    }

    /** 結束後看不到裡面的工作，所以整個排程類別一起記住。 */
    @Test
    void 執行時清掉自己欄位的工作也記得住() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        inUnit(() -> {
            assertFalse(runs(plugin, wrap(loader, Once.class, this.job(loader, First.class))));
            for (int i = 0; i < 9; ++i) {
                assertTrue(runs(plugin, wrap(loader, Once.class, this.job(loader, First.class))), "第 " + i + " 次");
            }
            this.crosses = false;
            assertTrue(runs(plugin, wrap(loader, Once.class, this.job(loader, Second.class))));
        });
    }

    /** 裡面的工作和外層的類別各自記住、各自忘記。 */
    @Test
    void 忘記裡面的工作之後外層仍然記得() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        inUnit(() -> {
            NativeAccess.afterTask(plugin, wrap(loader, Once.class, this.job(loader, First.class)), NativeAccess.claims() - 1);
            final Entrance inner = Entrance.task(wrap(loader, Once.class, this.job(loader, First.class)), "Native");
            assertNotNull(inner);
            this.time.addAndGet(MINUTE);
            runs(plugin, wrap(loader, Once.class, this.job(loader, Second.class))); // 只記到外層
            this.crosses = false;
            for (int i = 0; i < 3; ++i) {
                assertTrue(runs(plugin, wrap(loader, Once.class, this.job(loader, First.class))), "第 " + i + " 次");
            }
            assertFalse(inner.borrows());
        });
    }

    /** 函式庫外掛的類別替很多外掛執行工作：只有真的存取過的那個外掛受影響。 */
    @Test
    void 同一個類別由兩個外掛登記時分開計算() throws Exception {
        final ClassLoader library = loader("Library");
        final Plugin one = this.owner("One");
        final Plugin two = this.owner("Two");
        final Runnable run = this.job(library, First.class);
        final RegisteredListener mine = listener(one, run);
        final RegisteredListener other = listener(two, run);
        inUnit(() -> {
            runs(one, run);
            fire(mine);
            this.crosses = false;
            assertFalse(runs(two, run));
            assertTrue(runs(one, run));
            assertTrue(NativeAccess.waitsIn(mine));
            assertFalse(NativeAccess.waitsIn(other));
        });
    }

    @Test
    void 工作與監聽者互不影響() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader, First.class);
        final RegisteredListener crossing = listener(plugin, run);
        final RegisteredListener local = listener(plugin, run);
        inUnit(() -> {
            fire(crossing);
            this.crosses = false;
            fire(local);
            assertTrue(NativeAccess.waitsIn(crossing));
            assertFalse(NativeAccess.waitsIn(local)); // 同一個方法，但不是這一次登記的
            assertFalse(runs(plugin, run));
        });
    }

    /** 外層的監聽者呼叫核心又觸發事件：兩層的核心操作都還沒做完。之後才輪到的監聽者不算。 */
    @Test
    void 每一層事件的監聽者都要記下() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        final RegisteredListener inner = listener(plugin, this.job(loader, First.class));
        final Runnable nested = () -> {
            try {
                fire(inner);
            } catch (final Exception e) {
                throw new AssertionError(e);
            }
        };
        final RegisteredListener outer = new RegisteredListener(new Listener() {}, (listener, event) -> nested.run(), EventPriority.NORMAL, plugin, false);
        final RegisteredListener later = new RegisteredListener(new Listener() {}, (listener, event) -> {}, EventPriority.NORMAL, plugin, false);
        inUnit(() -> {
            fire(outer, later);
            assertTrue(NativeAccess.waitsIn(inner));
            assertTrue(NativeAccess.waitsIn(outer));
            assertFalse(NativeAccess.waitsIn(later));
        });
    }

    @Test
    void 指令各自計算() throws Exception {
        final Plugin plugin = this.owner("Native");
        final ClassLoader loader = loader("Native");
        final CommandContext<CommandSourceStack> crossing = this.command(plugin, "crossing");
        final CommandContext<CommandSourceStack> local = this.command(plugin, "local");
        final Runnable run = this.job(loader, First.class);
        inUnit(() -> {
            assertFalse(typed(crossing, run));
            this.crosses = false;
            assertFalse(typed(local, run));
            assertTrue(typed(crossing, run));
            this.time.addAndGet(MINUTE);
            assertTrue(typed(crossing, run));
            assertFalse(typed(crossing, run));
        });
    }

    private CommandContext<CommandSourceStack> command(final Plugin plugin, final String name) throws Exception {
        final class Owned extends org.bukkit.command.Command implements org.bukkit.command.PluginIdentifiableCommand {
            Owned() { super(name); }
            @Override public boolean execute(final org.bukkit.command.CommandSender sender, final String label, final String[] args) { return true; }
            @Override public Plugin getPlugin() { return plugin; }
        }
        final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        final var constructor = io.papermc.paper.command.brigadier.bukkit.BukkitCommandNode.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        final var node = (com.mojang.brigadier.tree.CommandNode<?>)constructor.newInstance(name, new Owned(), null);
        @SuppressWarnings({"unchecked", "rawtypes"})
        final var root = (com.mojang.brigadier.tree.RootCommandNode)dispatcher.getRoot();
        root.addChild(node);
        return new com.mojang.brigadier.context.CommandContextBuilder<CommandSourceStack>(dispatcher, null, dispatcher.getRoot(), 0)
            .withNode(dispatcher.getRoot().getChild(name), com.mojang.brigadier.context.StringRange.between(0, name.length())).build(name);
    }

    /** 玩家輸入一次指令。@return 開始執行時有沒有權杖 */
    private static boolean typed(final CommandContext<CommandSourceStack> context, final Runnable run) {
        RegionAccess.safepoint();
        final int before = NativeAccess.claims();
        PluginCalls.enterTypedCommand(null, context, true);
        final boolean held = PluginCalls.GATE.hasToken();
        run.run();
        PluginCalls.afterCommand(context, before);
        return held;
    }

    // ───── 忘記 ─────

    @Test
    void 一分鐘沒有用到就忘記並在之後重新記住() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        inUnit(() -> {
            runs(plugin, run);
            this.crosses = false;
            this.time.addAndGet(MINUTE - 1L);
            for (int i = 0; i < 5_000; ++i) {
                assertTrue(runs(plugin, run), "和執行幾次無關");
            }
            this.crosses = true;
            assertTrue(runs(plugin, run)); // 又用到，重新算起
            this.crosses = false;
            this.time.addAndGet(MINUTE - 1L);
            assertTrue(runs(plugin, run));
            assertTrue(runs(plugin, run));
            this.time.addAndGet(1L);
            assertTrue(runs(plugin, run));
            for (int i = 0; i < 3; ++i) {
                assertFalse(runs(plugin, run));
            }
            assertFalse(Entrance.anyTask());
            this.crosses = true;
            assertFalse(runs(plugin, run));
            assertTrue(runs(plugin, run));
        });
    }

    /** 例如每小時執行一次、每次都改別的區域的工作：忘記的話每次都是做到一半才存取，比較容易看到例外。 */
    @Test
    void 很久才執行一次但每次都用到的不會忘記() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        inUnit(() -> {
            runs(plugin, run);
            for (int i = 0; i < 10; ++i) {
                this.time.addAndGet(MINUTE * 60L);
                assertTrue(runs(plugin, run), "第 " + i + " 次");
            }
        });
    }

    /** 第一個區域拿到權杖、還沒用到時，第二個區域就開始執行同一種工作。 */
    @Test
    void 每小時一次的工作在兩個區域同時執行也不會忘記() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        inUnit(() -> runs(plugin, run));
        for (int hour = 0; hour < 3; ++hour) {
            this.time.addAndGet(MINUTE * 60L);
            final CountDownLatch holding = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final TickThread first = thread("區域一", () -> {
                RegionAccess.safepoint();
                NativeAccess.beforeTask(plugin, run);
                final int before = NativeAccess.claims();
                holding.countDown();
                assertTrue(PluginCalls.GATE.hasToken());
                Thread.sleep(50L);
                run.run();
                NativeAccess.afterTask(plugin, run, before);
            }, failure);
            assertTrue(holding.await(10L, TimeUnit.SECONDS));
            final TickThread second = thread("區域二", () -> assertTrue(runs(plugin, run), "第二個區域沒有先取得"), failure);
            join(second, failure);
            join(first, failure);
        }
    }

    @Test
    void 每忘記一次就記久一倍而且有上限() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        final RegisteredListener listener = listener(plugin, run);
        Something.HANDLERS.register(listener);
        inUnit(() -> {
            for (final int minutes : new int[] {1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 1024}) {
                this.crosses = true;
                runs(plugin, run);
                RegionAccess.safepoint();
                fire(listener);
                this.crosses = false;
                this.time.addAndGet(minutes * MINUTE - 1L);
                for (int i = 0; i < 3; ++i) {
                    assertTrue(runs(plugin, run), "工作 " + minutes);
                    assertTrue(actionHolds(), "監聽者 " + minutes);
                }
                this.time.addAndGet(1L);
                assertTrue(runs(plugin, run), "工作 " + minutes);
                assertTrue(actionHolds(), "監聽者 " + minutes);
                assertFalse(runs(plugin, run), "工作 " + minutes);
                assertFalse(actionHolds(), "監聽者 " + minutes);
            }
            this.crosses = true;
            runs(plugin, run);
            NativeAccess.forget(plugin); // 重新載入之後重新算起
            runs(plugin, run);
            this.crosses = false;
            this.time.addAndGet(MINUTE);
            assertTrue(runs(plugin, run));
            assertFalse(runs(plugin, run));
        });
    }

    /** @return 可能觸發事件的動作開始前有沒有先取得權杖 */
    private static boolean actionHolds() {
        RegionAccess.safepoint();
        ActionHold.beforeAction(EVENTS);
        return PluginCalls.GATE.hasToken();
    }

    /** 記住的時間過了，而且已經又取得過一次：下一次 {@link Entrance#skips} 就會忘記。 */
    private Entrance expiring() {
        final Entrance entrance = new Entrance("Native", Entrance.Use.TASK);
        entrance.borrowed(null);
        this.expire(entrance);
        return entrance;
    }

    private void expire(final Entrance entrance) {
        this.time.addAndGet(Entrance.FORGET_NANOS_MOST);
        assertFalse(entrance.skips());
        final PluginContext context = new PluginContext();
        entrance.acquired(context);
        Entrance.settle(context);
    }

    /** 看時間的當下，別的執行緒做了一件事。 */
    private void during(final Runnable other) {
        Entrance.clock = () -> {
            final long now = this.time.get();
            Entrance.clock = this.time::get;
            this.time.incrementAndGet();
            other.run();
            return now;
        };
    }

    @Test
    void 正要忘記時別的執行緒剛存取就不忘記() throws Exception {
        this.owner("Native");
        final Entrance entrance = new Entrance("Native", Entrance.Use.TASK);
        entrance.borrowed(null);
        final long last = this.time.get();
        this.expire(entrance);
        entrance.borrowed(null); // 剛看完時間、還沒忘記的時候
        assertFalse(entrance.forget(last));
        assertTrue(entrance.borrows());
        assertTrue(Entrance.anyTask());
        assertFalse(entrance.skips(), "從那次存取重新算起");
    }

    @Test
    void 正在存取時別的執行緒剛忘記就重新記住() throws Exception {
        this.owner("Native");
        final Entrance borrowed = this.expiring();
        final AtomicInteger forgotten = new AtomicInteger();
        this.during(() -> forgotten.addAndGet(borrowed.skips() ? 1 : 0));
        borrowed.borrowed(null);
        assertTrue(borrowed.borrows());
        final Entrance used = this.expiring();
        this.during(() -> forgotten.addAndGet(used.skips() ? 1 : 0));
        used.used();
        assertEquals(2, forgotten.get(), "真的在那個時候忘記過");
        assertTrue(used.borrows());
        assertTrue(Entrance.anyTask());
    }

    @Test
    void 忘記與記住同時發生時一定留下記住的() throws Exception {
        this.owner("Native");
        final Entrance entrance = this.expiring();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CyclicBarrier barrier = new CyclicBarrier(2);
        final int[] forgotten = {0};
        final int rounds = 20_000;
        final Thread other = thread("存取", () -> {
            for (int i = 0; i < rounds; ++i) {
                barrier.await(10L, TimeUnit.SECONDS);
                entrance.borrowed(null);
                barrier.await(10L, TimeUnit.SECONDS);
            }
        }, failure);
        for (int i = 0; i < rounds; ++i) {
            barrier.await(10L, TimeUnit.SECONDS);
            if (entrance.skips()) {
                ++forgotten[0];
            }
            barrier.await(10L, TimeUnit.SECONDS);
            assertTrue(entrance.borrows(), "第 " + i + " 次");
            assertTrue(Entrance.anyTask());
            this.expire(entrance);
        }
        join(other, failure);
        System.out.println("同時發生 " + rounds + " 次，其中先忘記再重新記住 " + forgotten[0] + " 次");
    }

    // ───── 做到一半等不到之後停一陣子 ─────

    /** 別的區域一直拿著權杖，直到結束。 */
    private final class Hog implements AutoCloseable {
        private final CountDownLatch over = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final TickThread thread;

        private Hog() throws Exception {
            final CountDownLatch held = new CountDownLatch(1);
            this.thread = BorrowEntranceTest.thread("一直持有", () -> {
                PluginCalls.GATE.keepToken("別人");
                held.countDown();
                this.over.await();
            }, this.failure);
            assertTrue(held.await(10L, TimeUnit.SECONDS));
        }

        @Override
        public void close() throws Exception {
            this.over.countDown();
            join(this.thread, this.failure);
        }
    }

    /** @return 執行一次區域，途中有沒有等 */
    private static boolean waits(final Body body) throws Exception {
        final AtomicBoolean waited = new AtomicBoolean();
        inUnit(() -> {
            body.run();
            waited.set(PluginContext.current().midwayWait != NativeAccess.MIDWAY_WAIT_NANOS);
        });
        return waited.get();
    }

    /** 例如載入區塊的回呼：不屬於任何一種入口，永遠是做到一半才存取。 */
    @Test
    void 記不住的入口等不到之後停一陣子() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable callback = this.job(loader("Native"), First.class);
        try (Hog hog = new Hog()) {
            int waited = 0;
            for (int i = 0; i < 20; ++i) {
                waited += waits(callback::run) ? 1 : 0;
            }
            assertEquals(1, waited, "執行 20 次區域只等第一次");
            for (final int seconds : new int[] {1, 2, 4, 8, 16, 32, 60, 60}) {
                this.time.addAndGet(TimeUnit.SECONDS.toNanos(seconds) - 1L);
                assertFalse(waits(callback::run), seconds + " 秒之前");
                this.time.addAndGet(1L);
                assertTrue(waits(callback::run), seconds + " 秒之後");
                assertFalse(waits(callback::run), seconds + " 秒之後又等不到");
            }
            NativeAccess.forget(plugin);
            assertTrue(waits(callback::run), "停用之後重新算起");
            this.time.addAndGet(MidwayWaits.FIRST_NANOS);
            assertTrue(waits(callback::run), "停用之後重新算起");
        }
    }

    @Test
    void 等到一次就重新算起() throws Exception {
        this.owner("Native");
        final Runnable callback = this.job(loader("Native"), First.class);
        try (Hog hog = new Hog()) {
            assertTrue(waits(callback::run));
            this.time.addAndGet(MidwayWaits.FIRST_NANOS);
            assertTrue(waits(callback::run));
            this.time.addAndGet(MidwayWaits.FIRST_NANOS * 2L);
            inUnit(() -> {
                PluginContext.current().midwayWait = TimeUnit.SECONDS.toNanos(20L); // 測試的電腦可能很忙
                new Thread(() -> {
                    try {
                        Thread.sleep(20L);
                    } catch (final InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    hog.over.countDown();
                }).start();
                callback.run();
                assertTrue(PluginContext.current().lent);
            });
        }
        try (Hog hog = new Hog()) {
            assertTrue(waits(callback::run));
            this.time.addAndGet(MidwayWaits.FIRST_NANOS);
            assertTrue(waits(callback::run), "又從 1 秒開始");
        }
    }

    @Test
    void 幾個區域同時等不到只算一次() throws Exception {
        this.owner("Native");
        final long start = this.time.get();
        for (int i = 0; i < 5; ++i) {
            MidwayWaits.UNKNOWN.missed("Native", start);
        }
        assertTrue(MidwayWaits.UNKNOWN.isResting("Native"));
        this.time.addAndGet(MidwayWaits.FIRST_NANOS);
        assertFalse(MidwayWaits.UNKNOWN.isResting("Native"));
    }

    /** 平常都借得到、隔很久才等不到一次的外掛，不可以越停越久。 */
    @Test
    void 停完之後隔了一陣子才等不到的重新算起() throws Exception {
        this.owner("Native");
        MidwayWaits.UNKNOWN.missed("Native", this.time.get());
        this.time.addAndGet(MidwayWaits.FIRST_NANOS + MidwayWaits.APART_NANOS - 1L);
        MidwayWaits.UNKNOWN.missed("Native", this.time.get());
        this.time.addAndGet(MidwayWaits.FIRST_NANOS * 2L - 1L);
        assertTrue(MidwayWaits.UNKNOWN.isResting("Native"), "還算連續，加倍");
        this.time.addAndGet(1L + MidwayWaits.APART_NANOS);
        MidwayWaits.UNKNOWN.missed("Native", this.time.get());
        this.time.addAndGet(MidwayWaits.FIRST_NANOS - 1L);
        assertTrue(MidwayWaits.UNKNOWN.isResting("Native"));
        this.time.addAndGet(1L);
        assertFalse(MidwayWaits.UNKNOWN.isResting("Native"), "又從 1 秒開始");
    }

    /** 同一次執行區域裡前面已經等掉大半，剩下的時間不夠，不代表平常也等不到。 */
    @Test
    void 只剩一點時間時等不到不算() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable callback = this.job(loader("Native"), First.class);
        final RegisteredListener listener = listener(plugin, callback);
        try (Hog hog = new Hog()) {
            for (final Body body : new Body[] {callback::run, () -> fire(listener), () -> fire(listener)}) {
                inUnit(() -> {
                    PluginContext.current().midwayWait = NativeAccess.MIDWAY_WAIT_NANOS / 2L - 1L;
                    body.run();
                    assertFalse(PluginContext.current().lent);
                });
            }
            assertFalse(MidwayWaits.UNKNOWN.isResting("Native"));
            assertFalse(MidwayWaits.KNOWN.isResting("Native"));
            assertTrue(waits(callback::run), "下次照樣等");
            assertTrue(MidwayWaits.UNKNOWN.isResting("Native"));
        }
    }

    /** 第一次一定是做到一半才等，下次就會先取得，所以不受記不住的入口影響，也不算進去。 */
    @Test
    void 記得住的入口第一次照樣等() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        try (Hog hog = new Hog()) {
            assertTrue(waits(run::run));
            assertTrue(MidwayWaits.UNKNOWN.isResting("Native"));
            for (int i = 0; i < 3; ++i) {
                final RegisteredListener listener = listener(plugin, run);
                assertTrue(waits(() -> fire(listener)), "第 " + i + " 個監聽者");
                assertTrue(NativeAccess.waitsIn(listener));
            }
            assertFalse(MidwayWaits.KNOWN.isResting("Native"));
        }
    }

    /** 沒有動作會替這個事件先取得權杖，所以記住了也沒有用。 */
    @Test
    void 記住之後還是做到一半才等的也會停() throws Exception {
        final Plugin plugin = this.owner("Native");
        final RegisteredListener listener = listener(plugin, this.job(loader("Native"), First.class));
        try (Hog hog = new Hog()) {
            int waited = 0;
            for (int i = 0; i < 20; ++i) {
                this.time.addAndGet(1L);
                waited += waits(() -> fire(listener)) ? 1 : 0;
            }
            assertEquals(2, waited);
        }
    }

    /** 由伺服器真正的排程器執行，才認得出是工作。 */
    @Test
    void 全域區域的工作第一次照樣等而且記得住() throws Exception {
        final Plugin plugin = this.owner("Native");
        final ClassLoader loader = loader("Native");
        final Runnable callback = this.job(loader, Second.class);
        final var scheduler = new io.papermc.paper.threadedregions.scheduler.FoliaGlobalRegionScheduler();
        final AtomicBoolean held = new AtomicBoolean();
        this.watch = () -> held.set(PluginCalls.GATE.hasToken());
        final Consumer<Object> run = wrap(loader, Scheduler.class, this.job(loader, First.class));
        try (Hog hog = new Hog()) {
            assertTrue(waits(callback::run));
            scheduler.run(plugin, run::accept);
            assertTrue(waits(scheduler::tick));
            assertFalse(MidwayWaits.KNOWN.isResting("Native"));
        }
        inUnit(() -> {
            scheduler.run(plugin, run::accept);
            scheduler.tick();
            assertTrue(held.get(), "開始之前先取得");
            assertFalse(PluginCalls.GATE.hasToken(), "做完就歸還");
        });
    }

    /** 權杖一直換手，但做到一半的人沒有排進名單。 */
    @Test
    void 權杖輪流換手時等得到() throws Exception {
        this.owner("Native");
        final Runnable callback = this.job(loader("Native"), First.class);
        for (final int rivals : new int[] {1, 3, 7}) {
            final AtomicBoolean stop = new AtomicBoolean();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final List<TickThread> all = new ArrayList<>();
            for (int i = 0; i < rivals; ++i) {
                all.add(thread("對手 " + i, () -> {
                    while (!stop.get()) {
                        PluginCalls.GATE.keepToken("別人");
                        spin(200_000L);
                        RegionAccess.safepoint();
                        spin(100_000L);
                    }
                }, failure));
            }
            final int[] got = {0};
            final int rounds = 40;
            for (int i = 0; i < rounds; ++i) {
                this.time.addAndGet(MidwayWaits.MOST_NANOS);
                inUnit(() -> {
                    callback.run();
                    got[0] += PluginContext.current().lent ? 1 : 0;
                });
            }
            stop.set(true);
            for (final TickThread thread : all) {
                join(thread, failure);
            }
            System.out.println("對手 " + rivals + " 個，" + rounds + " 次裡等到 " + got[0] + " 次");
            if (rivals == 1) {
                assertTrue(got[0] >= rounds / 4, "只等到 " + got[0] + " 次");
            }
        }
    }

    private static void spin(final long nanos) {
        final long start = System.nanoTime();
        while (System.nanoTime() - start < nanos) {
            Thread.onSpinWait();
        }
    }

    /** 事件不一定真的觸發，所以看的是動作先取得權杖的時候。 */
    @Test
    void 不相干的動作不會讓監聽者被忘記() throws Exception {
        final Plugin plugin = this.owner("Native");
        final RegisteredListener listener = listener(plugin, this.job(loader("Native"), First.class));
        Something.HANDLERS.register(listener);
        inUnit(() -> {
            fire(listener);
            this.time.addAndGet(MINUTE * 60L);
            for (int i = 0; i < 5; ++i) {
                RegionAccess.safepoint();
                ActionHold.beforeAction(ActionHold.ANY);
                assertTrue(PluginCalls.GATE.hasToken(), "第 " + i + " 次");
            }
            assertTrue(actionHolds(), "可能觸發它的動作還沒有過");
            assertTrue(NativeAccess.waitsIn(listener));
            assertFalse(actionHolds());
        });
    }

    @Test
    void 監聽者沒有用到時動作不再先取得權杖() throws Exception {
        final Plugin plugin = this.owner("Native");
        final RegisteredListener listener = listener(plugin, this.job(loader("Native"), First.class));
        Something.HANDLERS.register(listener);
        inUnit(() -> {
            assertFalse(ActionHold.beforeAction(EVENTS));
            assertFalse(PluginCalls.GATE.hasToken());
            fire(listener);
            this.time.addAndGet(MINUTE);
            RegionAccess.safepoint();
            assertFalse(ActionHold.beforeAction(EVENTS));
            assertTrue(PluginCalls.GATE.hasToken());
            ActionHold.beforeAction(EVENTS); // 已經持有，不會忘記
            assertNotNull(NativeAccess.anyListener());
            RegionAccess.safepoint();
            ActionHold.beforeAction(EVENTS);
            assertFalse(PluginCalls.GATE.hasToken());
            assertFalse(NativeAccess.waitsInEvents());
            assertFalse(ActionHold.isActive());
        });
    }

    @Test
    void 外掛停用後不殘留() throws Exception {
        final Plugin plugin = this.owner("Native");
        final Plugin other = this.owner("Other");
        final Runnable run = this.job(loader("Native"), First.class);
        final RegisteredListener listener = listener(plugin, run);
        inUnit(() -> {
            runs(plugin, run);
            runs(other, run);
            fire(listener);
            this.enabled.set(false);
            NativeAccess.forget(plugin);
            this.crosses = false;
            assertFalse(runs(plugin, run));
            assertFalse(NativeAccess.waitsInEvents());
            assertTrue(runs(other, run));
            this.crosses = true; // 別的區域還在執行它的程式碼
            runs(plugin, run);
            fire(listener);
            this.crosses = false;
            assertFalse(runs(plugin, run));
            assertFalse(NativeAccess.waitsInEvents());
        });
    }

    /** 已經忘記的也要清掉，不然之後用同一個物件登記時會沿用加長過的時間。 */
    @Test
    void 外掛停用後監聽者與指令都不留下() throws Exception {
        final Plugin plugin = this.owner("Native");
        final RegisteredListener listener = listener(plugin, this.job(loader("Native"), First.class));
        final Object command = new Object();
        final Object forgotten = new Object();
        final Object other = new Object();
        Entrance.objectBorrowed(listener, Entrance.Use.LISTENER, "Native", plugin);
        Entrance.objectBorrowed(command, Entrance.Use.COMMAND, "Native", plugin);
        Entrance.objectBorrowed(other, Entrance.Use.COMMAND, "Other", this.owner("Other"));
        final Entrance entrance = Entrance.objectBorrowed(forgotten, Entrance.Use.COMMAND, "Native", plugin);
        this.expire(entrance);
        assertTrue(entrance.skips());
        NativeAccess.forget(plugin);
        for (final Object each : List.of(listener, command, forgotten)) {
            assertNull(Entrance.object(each));
        }
        assertNotNull(Entrance.object(other));
    }

    @Test
    void 關閉借用時不記也不取得() throws Exception {
        this.configure(false);
        final Plugin plugin = this.owner("Native");
        final Runnable run = this.job(loader("Native"), First.class);
        final RegisteredListener listener = listener(plugin, run);
        inUnit(() -> {
            for (int i = 0; i < 3; ++i) {
                assertFalse(runs(plugin, run));
                fire(listener);
            }
            assertFalse(NativeAccess.waitsInEvents());
        });
    }

    /** 很多區域同時記住與忘記同一批入口：不可以停住，之後的狀態仍然正確。 */
    @Test
    void 多條執行緒同時記住與忘記() throws Exception {
        final ClassLoader loader = loader("Native");
        final Plugin plugin = this.owner("Native");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch go = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        final List<RegisteredListener> listeners = new ArrayList<>();
        final ThreadLocal<Boolean> crossing = ThreadLocal.withInitial(() -> false);
        final BooleanSupplier sometimes = () -> crossing.get() && cross();
        final Runnable first = (Runnable)loader.loadClass(First.class.getName()).getConstructor(BooleanSupplier.class).newInstance(sometimes);
        final Runnable second = (Runnable)loader.loadClass(Second.class.getName()).getConstructor(BooleanSupplier.class).newInstance(sometimes);
        for (int i = 0; i < 4; ++i) {
            listeners.add(listener(plugin, first));
        }
        for (int t = 0; t < 4; ++t) {
            final int id = t;
            threads.add(thread("區域 " + t, () -> {
                assertTrue(go.await(10L, TimeUnit.SECONDS));
                for (int i = 0; i < 3_000; ++i) {
                    crossing.set((i + id * 31) % 150 == 0);
                    this.time.addAndGet(MINUTE / 40L);
                    runs(plugin, (i & 1) == 0 ? first : second);
                    fire(listeners.get(i % listeners.size()));
                }
            }, failure));
        }
        go.countDown();
        for (final Thread thread : threads) {
            join(thread, failure);
        }
        inUnit(() -> {
            for (final Runnable run : List.of(first, second)) {
                crossing.set(true);
                runs(plugin, run);
                NativeAccess.forget(plugin);
                runs(plugin, run);
                crossing.set(false);
                this.time.addAndGet(MINUTE);
                assertTrue(runs(plugin, run));
                assertFalse(runs(plugin, run));
            }
        });
    }
}
