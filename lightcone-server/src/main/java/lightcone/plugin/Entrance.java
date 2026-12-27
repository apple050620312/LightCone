package lightcone.plugin;

import com.google.common.collect.MapMaker;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * 標示支援區域執行緒的外掛的一個入口：一種排程工作、一個監聽者、一個指令，或一種生物行為。存取過別的區域的入口，之後在開始
 * 之前先取得權杖；同一個外掛的其他入口不受影響。
 *
 * <p>最後一次存取別的區域之後過了 {@link #FORGET_NANOS}，而且這之後又取得過一次權杖、執行完確定沒有用到，下一次就忘記；之後又存取時再
 * 記住。看時間而不是次數，因為很多生物共用同一個入口時，再多的次數也很快就用完。忘記之後的第一次存取是在做到一半時，權杖在
 * 別人手上就會丟出例外；所以每忘記一次，下次就多記一倍的時間，最多 {@link #FORGET_NANOS_MOST}。很久才執行一次、但每次都會存取
 * 的入口不會忘記。沒有再取得過權杖的入口也不會忘記，例如只在啟動時執行一次的指令：分不出來它是不會再執行，還是下次仍然會
 * 存取。只有真的要取得權杖時才看時間，沒有記住任何入口時，核心在每個入口只多讀一個 {@code volatile} 欄位。
 *
 * <p>記住與忘記都在 {@link #LOCK} 裡改變，各種 {@code volatile} 旗標一定和內容一致。
 */
final class Entrance {

    static final long FORGET_NANOS = TimeUnit.MINUTES.toNanos(1L);
    static final long FORGET_NANOS_MOST = FORGET_NANOS * 1024L;
    /** 測試時可以換掉。 */
    static volatile LongSupplier clock = System::nanoTime;
    /** 外掛的排程類別包了幾層還會往裡面找。 */
    private static final int MAX_WRAPPERS = 4;

    enum Use { TASK, LISTENER, COMMAND, MOB }

    private static final Object LOCK = new Object();
    /** 目前記住的入口。 */
    private static final Set<Entrance> REMEMBERED = new HashSet<>();
    /** 記住過的監聽者與指令，用同一個物件比較，而且不會讓取消登記的留在記憶體裡。 */
    private static final Map<Object, Entrance> OBJECTS = new MapMaker().weakKeys().makeMap();
    private static final ClassValue<Kind> KINDS = new ClassValue<>() {
        @Override
        protected Kind computeValue(final Class<?> type) {
            return new Kind(type);
        }
    };

    private static volatile boolean tasks;
    private static volatile boolean commands;
    private static volatile boolean mobs;
    /** 隨便一個記住的監聽者；沒有時是 {@code null}。 */
    private static volatile @Nullable Entrance listener;

    /** 統計與取得權杖時歸在哪個外掛。 */
    final String plugin;
    private final Use use;
    /** 監聽者或指令；用類別分辨的是 {@code null}。 */
    private final @Nullable WeakReference<Object> object;
    /** 最後一次存取別的區域的時間。 */
    private volatile long lastUsed;
    /** 記住的時間過了之後，又取得過一次權杖，執行完也確定沒有用到；內容是當時的 {@link #lastUsed}，之後又存取就不算了。 */
    private volatile long spared;
    /** 多久沒有用到才忘記。只在 {@link #LOCK} 裡改變。 */
    private volatile long remembers = FORGET_NANOS;
    /** 這次從什麼時候開始記住。 */
    private volatile long since;
    private volatile boolean borrows;

    Entrance(final String plugin, final Use use) {
        this(plugin, use, null);
    }

    private Entrance(final String plugin, final Use use, final @Nullable Object object) {
        this.plugin = plugin;
        this.use = use;
        this.object = object == null ? null : new WeakReference<>(object);
    }

    // ───── 找出是哪一個入口 ─────

    static boolean anyTask() {
        return tasks;
    }

    static boolean anyCommand() {
        return commands;
    }

    static boolean anyMob() {
        return mobs;
    }

    static @Nullable Entrance anyListener() {
        return listener;
    }

    /**
     * 每一層都要看：工作可能在執行時清掉自己的欄位，結束後看不到裡面，記下的就是外層的類別。
     *
     * @return 記住的入口，有好幾層時是最裡面的；沒有時是 {@code null}
     */
    static @Nullable Entrance task(final Object run, final String plugin) {
        Entrance found = null;
        Object current = run;
        for (int i = 0; current != null && i <= MAX_WRAPPERS; ++i) {
            final Entrance entrance = KINDS.get(current.getClass()).entrances.get(plugin);
            if (entrance != null && entrance.borrows) {
                found = entrance;
            }
            current = Kind.inside(current);
        }
        return found;
    }

    /** @return 沒有記住過時是 {@code null} */
    static @Nullable Entrance object(final Object listenerOrCommand) {
        return OBJECTS.get(listenerOrCommand);
    }

    static Entrance taskBorrowed(final Object run, final String plugin, final @Nullable Plugin owner) {
        final Entrance entrance = Kind.of(run).entrances.computeIfAbsent(plugin, name -> new Entrance(name, Use.TASK));
        entrance.borrowed(owner);
        return entrance;
    }

    static Entrance objectBorrowed(final Object listenerOrCommand, final Use use, final String plugin, final @Nullable Plugin owner) {
        final Entrance known = OBJECTS.get(listenerOrCommand);
        final Entrance entrance = known == null ? new Entrance(plugin, use, listenerOrCommand) : known;
        entrance.borrowed(owner);
        return entrance;
    }

    /**
     * 一個類別的工作。外掛通常把所有工作交給同一個排程類別執行，伺服器看到的全部是那個類別的 lambda；所以裡面剛好帶著一個工作
     * 時，改看那個工作的類別。
     */
    private static final class Kind {
        /** 依登記的外掛分開：函式庫外掛的類別會替很多外掛執行工作。 */
        private final Map<String, Entrance> entrances = new ConcurrentHashMap<>(1);
        private final @Nullable Field work;
        private final @Nullable Field receiver;

        private Kind(final Class<?> type) {
            Field work = null;
            Field receiver = null;
            try {
                int works = 0;
                int fields = 0;
                for (final Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    ++fields;
                    if (isWork(field.getType())) {
                        ++works;
                        work = field;
                    } else {
                        receiver = field;
                    }
                }
                if (works != 1) {
                    work = null;
                }
                // 用方法參考或在 lambda 裡用到 this 時，工作放在那個物件的欄位裡
                if (!type.isHidden() || fields != 1 || work != null || receiver == null || receiver.getType().isPrimitive()) {
                    receiver = null;
                }
                if (work != null) {
                    work.setAccessible(true);
                }
                if (receiver != null) {
                    receiver.setAccessible(true);
                }
            } catch (final RuntimeException | LinkageError _) {
                work = null; // 欄位的類別不存在，或模組不允許：看不到裡面，就用外層的類別
                receiver = null;
            }
            this.work = work;
            this.receiver = receiver;
        }

        private static boolean isWork(final Class<?> type) {
            return type == Runnable.class || type == Callable.class || type.isInterface() && type.getName().startsWith("java.util.function.");
        }

        static Kind of(final Object run) {
            Object current = run;
            for (int i = 0; i < MAX_WRAPPERS; ++i) {
                final Object inner = inside(current);
                if (inner == null) {
                    break;
                }
                current = inner;
            }
            return KINDS.get(current.getClass());
        }

        /** @return 往裡面一層的工作；沒有，或看不到時是 {@code null} */
        static @Nullable Object inside(final Object current) {
            final Field receiver = KINDS.get(current.getClass()).receiver;
            final Object held = receiver == null ? current : read(receiver, current);
            final Object inner = held == null ? null : read(KINDS.get(held.getClass()).work, held);
            return inner == null || inner == current || PluginTiers.ownerOf(inner.getClass()) == null ? null : inner;
        }

        private static @Nullable Object read(final @Nullable Field field, final Object from) {
            try {
                return field == null ? null : field.get(from);
            } catch (final IllegalAccessException _) {
                return null;
            }
        }
    }

    // ───── 記住與忘記 ─────

    boolean borrows() {
        return this.borrows;
    }

    /** @return 現在記住，而且是從 {@code time} 之後才記住的 */
    boolean rememberedSince(final long time) {
        return this.borrows && this.since - time >= 0L;
    }

    /**
     * 即將替這個入口取得權杖時呼叫。
     *
     * @return 不必取得：沒有記住，或太久沒有用到而剛剛忘記
     */
    boolean skips() {
        final long last = this.lastUsed; // 要在忘記之前讀，見 forget
        return !this.borrows || this.spared == last && this.forget(last);
    }

    /** 替這個入口取得權杖之後呼叫。太久沒有用到的話，工作單位結束時要用 {@link #settle} 看這次有沒有用到。 */
    void acquired(final PluginContext context) {
        final long last = this.lastUsed;
        if (this.borrows && clock.getAsLong() - last >= this.remembers) {
            context.idle = this;
            context.idleSince = last;
        }
    }

    /** 工作單位結束時呼叫。執行完才算，不然別的區域會在這次用到之前就把它忘記。有用到的話 {@link #lastUsed} 已經變了，記下也不算數。 */
    static void settle(final PluginContext context) {
        context.idle.spared = context.idleSince;
        context.idle = null;
    }

    /** 又存取了別的區域；沒有記住時不必理會。 */
    void used() {
        if (this.borrows) {
            this.borrowed(null); // 別的區域可能正好忘記，要重新記住
        }
    }

    /**
     * 這個入口存取了別的區域。
     *
     * @param owner 知道是哪個外掛時才有；已經停用的不再記住，它不會再有下一次
     */
    void borrowed(final @Nullable Plugin owner) {
        final long now = clock.getAsLong();
        this.lastUsed = now;
        if (this.borrows) { // 要在寫入時間之後才看，見 forget
            return;
        }
        synchronized (LOCK) {
            if (this.borrows || owner != null && !owner.isEnabled()) {
                return;
            }
            if (this.object != null) {
                final Object key = this.object.get();
                if (key == null) {
                    return;
                }
                final Entrance known = OBJECTS.putIfAbsent(key, this);
                if (known != null && known != this) {
                    known.lastUsed = now; // 別的區域同時記住了
                    return;
                }
            }
            this.since = now;
            this.borrows = true;
            REMEMBERED.removeIf(Entrance::isCollected);
            REMEMBERED.add(this);
            refresh();
        }
    }

    /** @param last 判斷太久沒有用到時的 {@link #lastUsed} */
    boolean forget(final long last) {
        synchronized (LOCK) {
            if (!this.borrows) {
                return true;
            }
            this.borrows = false;
            // 別的區域可能剛好又存取了：它先寫入時間再看 borrows，這裡先改 borrows 再看時間，兩邊不會同時錯過
            if (this.lastUsed != last) {
                this.borrows = true;
                return false;
            }
            this.remembers = Math.min(this.remembers * 2L, FORGET_NANOS_MOST);
            REMEMBERED.remove(this);
            refresh();
            return true;
        }
    }

    /** 外掛停用之後呼叫。 */
    static void forgetAll(final String plugin) {
        synchronized (LOCK) {
            OBJECTS.values().removeIf(entrance -> entrance.plugin.equals(plugin));
            if (REMEMBERED.removeIf(entrance -> entrance.plugin.equals(plugin) && entrance.reset() || entrance.isCollected())) {
                refresh();
            }
        }
    }

    private boolean reset() {
        this.borrows = false;
        this.remembers = FORGET_NANOS;
        return true;
    }

    private boolean isCollected() {
        return this.object != null && this.object.refersTo(null);
    }

    private static void refresh() {
        boolean tasks = false;
        boolean commands = false;
        boolean mobs = false;
        Entrance listener = null;
        for (final Entrance entrance : REMEMBERED) {
            switch (entrance.use) {
                case TASK -> tasks = true;
                case COMMAND -> commands = true;
                case MOB -> mobs = true;
                case LISTENER -> listener = entrance;
            }
        }
        Entrance.tasks = tasks;
        Entrance.commands = commands;
        Entrance.mobs = mobs;
        Entrance.listener = listener;
    }
}
