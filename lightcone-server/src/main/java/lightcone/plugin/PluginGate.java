package lightcone.plugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 協調沒有標示支援區域執行緒的外掛。
 *
 * <p>有兩種權利。<b>權杖</b>：同一時間只有一條執行緒在跑這類外掛的程式碼。<b>獨占</b>：其他區域全部停住，
 * 持有者可以存取任何區域。持有獨占的人一定同時持有權杖。
 *
 * <p>取得獨占時，其他執行緒會停在工作單位之間，或停在等權杖通知外掛的地方；之後就不再前進，所以處理函式看到的世界
 * 前後一致。等權杖的執行緒可能操作做到一半，但伺服器在通知外掛時本來就允許外掛改世界，獨占者可以直接存取它的區域。
 * 唯一的例外是互相卡在鎖上，這時只能讓另一邊先走。
 *
 * <p>標示支援的外掛停下來等別人做完一件事時（{@link #beginWait}），也算停住，手上的權利可以先給別人：它等的人可能正在等這些權利，
 * 或正因為有人要求獨占而停著。
 *
 * <p>權利、各執行緒的狀態與讓行紀錄都由 {@code mutex} 保護；歸還權利與改變自己的狀態一定在同一次持有內完成，
 * 否則別人會在空窗內誤判。需要等待的方法不可以在持有票券鎖、排程鎖或切區鎖時呼叫。
 *
 * @param <R> 區域的識別物件，用 {@code ==} 比較
 */
public final class PluginGate<R> {

    private enum State {
        /** 執行中。醒來後還沒做檢查的執行緒也算。 */
        RUNNING,
        /** 停在工作單位之間，沒有做到一半的操作。 */
        CLEAN,
        /** 工作單位開始之前等待獨占，沒有做到一半的操作。 */
        RESERVING,
        /** 工作單位開始之前等權杖，沒有做到一半的操作。 */
        CLAIMING,
        /** 停在通知外掛之前等權杖。操作做到一半，但別人可以存取它的區域。 */
        QUEUED,
        /**
         * 標示支援的外掛停下來等別人做完一件事，見 {@link PluginGate#beginWait}。別人可以先拿走它手上的權利；核心沒有做到一半的操作時，
         * 也可以存取它的區域。它不會自己離開這個狀態，協調器也不會喚醒它。
         */
        AWAITING,
        /** 外掛等到了，但自己的區域或原本的權利還在別人手上。能不能存取它的區域和 {@link #AWAITING} 相同。 */
        RETURNING,
        /** 持有權杖，等其他執行緒停住。 */
        BORROWING,
        /** 操作做到一半，等獨占歸還。獨占者卡在自己的鎖上時會帶著這個狀態繼續走，但只碰自己的區域。 */
        HELD,
        /** 權利在別人手上，還需要拿回來。剛從鎖上醒來時會帶著這個狀態執行到下一次檢查。 */
        YIELDED;

        boolean midOperation() {
            return this != CLEAN && this != RESERVING && this != CLAIMING;
        }

    }

    /** 一層外掛呼叫，最外面還有一層代表工作單位本身。只有自己的執行緒存取。 */
    private static final class Call {
        final GateStats stats;
        final boolean exclusive;
        final Call outer;
        /** 這段時間算在誰身上。平常是 {@link #stats}，見 {@link PluginGate#beginAside}。 */
        GateStats payer;
        /** touchForeign 與 enter 各自回報過幾次「別人前進過」。兩者的呼叫者不同，內層知道了外層也未必知道，不能共用。 */
        int seenByTouch;
        int seenByEnter;

        Call(GateStats stats, boolean exclusive, Call outer, int overtakes) {
            this.stats = stats;
            this.payer = stats;
            this.exclusive = exclusive;
            this.outer = outer;
            seenByTouch = overtakes;
            seenByEnter = overtakes;
        }
    }

    /** 還在執行的執行緒，以及它負責的區域。 */
    record Running<R>(Thread thread, R region) {}

    /** 等其他執行緒停住時要不要放棄。由等待的人呼叫，這時持有 mutex，不可以再呼叫這個類別，也不可以等待。 */
    interface Patience<R> {

        /** @param running 還沒停住的執行緒；停在這個類別裡等待的不算，輪到時會自己往前走 */
        boolean isOver(long waitedNanos, List<Running<R>> running);
    }

    private static final int NOT_DECLARED = -1;

    /** 一條執行緒。除了標明的欄位，其他執行緒只能在持有 mutex 時存取。 */
    private static final class Slot<R> {
        final Thread thread = Thread.currentThread();
        State state = State.RUNNING;
        boolean listed;
        R region;
        /** 權利要留到工作單位結束：用過獨占（核心剩下的步驟可能還會碰到別的區域），或開始之前就先取得權杖。 */
        boolean used;
        /** 這個工作單位用獨占碰過別的區域；權利被轉走時，那裡可能停在操作中途。 */
        boolean abroad;
        /** 這個工作單位等權杖時，自己的區域被別人存取過：手上的對象可能已經屬於別的區域。 */
        boolean touched;
        long waitStart;
        /** 等權杖的上限，超過就放棄；0 代表一直等。 */
        long tokenLimit;
        /** 上次超過上限時的 {@link PluginGate#releases}。之後還是同一個值，代表權杖仍在同一次持有裡。 */
        long missedAt = -1L;
        /** 不在排隊的外掛裡時，這個工作單位還可以等別人停住多久，用完就放棄；0 代表一直等。 */
        long limit;
        /** 見 {@link PluginGate#reserve}；沒有在用時是 null。 */
        Patience<R> patience;
        /** 關閉伺服器後才使用：上次取得權利、歸還或離開等待的時間，以及之後是否讓人等到逾時。 */
        long progressAt;
        boolean hung;
        /** 要不要計算用獨占停住其他人多久，以及累計時間和最後一次結束的時刻。 */
        boolean countsStops;
        long stoppedNanos;
        long releasedAt;
        /** 最近執行的外掛，用來歸屬別人的等待時間。 */
        GateStats blame;
        /** 正在執行 {@link TickStops} 時是它的統計：大家從頭等到尾，不能算在中途剛好輪到的外掛身上。 */
        GateStats stop;
        /** 最外層外掛呼叫的原因，通常是事件，只供診斷。 */
        Object cause;
        /** 以下到 {@link #asked} 只在 {@link State#AWAITING} 與 {@link State#RETURNING} 使用。從什麼時候開始等，以及等多久之後才讓別人先走。 */
        long awaitSince;
        long awaitPatience;
        /** 等待開始時，核心有沒有做到一半的操作。 */
        boolean midway;
        /** 這次等待已經讓別人先走過，下一個人不必再等。 */
        boolean gaveWay;
        /** 這次等待期間，原本持有的權杖或獨占給了別人，醒來後要拿回來。 */
        boolean gaveToken;
        boolean gaveExclusive;
        /** 等待之前的 {@link #touched}；等待期間重新記。 */
        boolean touchedBefore;
        /** 別人需要這條執行緒手上的獨占。只有它自己能放，見 {@link PluginGate#yieldExclusive()}。 */
        volatile boolean asked;
        volatile boolean signal;
        volatile boolean parked;
        /** 睡著時被叫醒的時間，0 代表沒有。 */
        long wokenAt;
        /** 持有權杖期間，因為自己卡在鎖上而讓別人前進過幾次；之前讀到的其他區域可能已經改變。 */
        volatile int overtakes;
        /** 這個工作單位裡，每次讓別人前進時自己正在執行什麼。有標示支援的外掛試過存取別的區域才記錄。 */
        final List<StackTraceElement[]> overtaken = new ArrayList<>();
        /** 等待有上限的外掛從什麼時候開始停住別人，以及是否已經提醒過。沒有上限時不提醒。 */
        long abroadSince;
        boolean reportedLong;

        // 只有自己存取，診斷時的讀取允許是舊值
        Call call;
        /** 確認過幾次堆疊，見 {@link StackRoom}。 */
        int turns;
        final Call unit = new Call(null, false, null, 0);
        long callStart;
        /** 這次獨占期間已經確認可以存取的區域。{@link #declaredAt} 和 {@link #overtakes} 不同就作廢。 */
        final Set<R> declared = Collections.newSetFromMap(new IdentityHashMap<>());
        int declaredAt = NOT_DECLARED;
        /** 這個工作單位裡存取過的其他區域，核心可能正在那裡做到一半，見 {@link PluginGate#kept}。 */
        final Set<R> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        /** 和 {@link #visited} 相同，依存取的順序，見 {@link PluginGate#visited(int)}。 */
        final List<R> visits = new ArrayList<>();
        /** 停下來等別人時，核心正在做到一半的其他區域。拿回獨占之後才清掉；拿不回來的話，留到工作單位結束或下一次等待。 */
        final Set<R> halfway = Collections.newSetFromMap(new IdentityHashMap<>());

        void visit(R region) {
            if (visited.add(region)) {
                visits.add(region);
            }
        }

        /** 停在外掛的程式碼或通知外掛之前，核心本來就允許別人在這時改動它的區域。 */
        boolean open() {
            return state == State.QUEUED || (state == State.AWAITING || state == State.RETURNING) && !midway;
        }

        @Override
        public String toString() {
            return thread.getName();
        }
    }

    /** 因為鎖循環，或持有者停下來等別人，而把權利轉走一次。權利只會由目前的持有者交出，所以紀錄是堆疊，最上層的 to 就是目前的持有者。 */
    private static final class Loan<R> {
        final Slot<R> from;
        final Slot<R> to;
        final boolean withExclusive;
        /** 出借者停下來等別人，不是卡在鎖上。 */
        final boolean awaiting;
        /** 出借者已經離開，歸還時跳過它。 */
        boolean fromDone;
        boolean toDone;

        Loan(Slot<R> from, Slot<R> to, boolean withExclusive, boolean awaiting) {
            this.awaiting = awaiting;
            this.from = from;
            this.to = to;
            this.withExclusive = withExclusive;
        }
    }

    /** 不登記擁有者。等這把鎖的執行緒馬上會醒，登記了就會被誤判成卡在鎖上。 */
    private static final class Mutex extends AbstractQueuedSynchronizer {
        private static final long serialVersionUID = 1L;

        void lock() {
            for (int i = 0; i < 200; i++) {
                if (getState() == 0 && tryAcquire(1)) {
                    return;
                }
                Thread.onSpinWait();
            }
            acquire(1);
        }

        void unlock() {
            release(1);
        }

        @Override
        protected boolean tryAcquire(int arg) {
            return compareAndSetState(0, 1);
        }

        @Override
        protected boolean tryRelease(int arg) {
            setState(0);
            return true;
        }
    }

    /** 等待的人反覆查看的條件。不寫成 lambda：第一次連結要多用好幾 KB 的堆疊，可能剛好不夠，見 {@link StackRoom}。 */
    private final class Awake implements BooleanSupplier {
        private final Slot<R> me;
        private final boolean forToken;

        /** @param me 沒有排進名單時是 null */
        Awake(Slot<R> me, boolean forToken) {
            this.me = me;
            this.forToken = forToken;
        }

        @Override
        public boolean getAsBoolean() {
            return me != null && me.signal || forToken && token == null;
        }
    }

    /** 因為鎖而可能一直重複的診斷，隔一段時間才輸出一次。 */
    private final class Notice {
        private boolean reported;
        private long last;

        /** @param reason 見 {@link PluginGate#report} */
        void report(Object... reason) {
            long now = threads.nanoTime();
            if (!reported || now - last >= config.reportNanos()) {
                reported = PluginGate.this.report(reason);
                last = now;
            }
        }
    }

    /** 跟著被移走的對象取得獨占時，最多讓卡在鎖上的人往前走幾次。 */
    private static final int MAX_FOLLOW_ROUNDS = 8;
    /**
     * 要存取的區域裡，核心做到一半而外掛停下來等別人時，最多等它這麼久，之後丟出例外。期間其他區域照常執行，所以等這麼久還沒做完，多半
     * 是它等的正好是要存取的人。例外會讓要存取的外掛只做一半，比多停一下更糟，所以不設得太短；也要比看門狗開始警告的 5 秒短。
     */
    private static final long MIDWAY_LIMIT_NANOS = 3_000_000_000L;
    /** 單次喚醒最多算這麼久，免得一次停頓就讓估計值跳得太高。 */
    private static final long MAX_WAKE_NANOS = 10_000_000L;
    /** {@link #awaitToken} 的結果。 */
    public enum Awaited {
        KEPT,
        /** 時間用完了，權杖還在別人手上。 */
        TIMED_OUT,
        /** 不該再等：別人正在等這條執行緒，或正在關閉。 */
        GAVE_UP
    }

    /** {@link #awaitToken} 每隔多久看一次。 */
    private static final long AWAIT_STEP_NANOS = 100_000L;
    /** 標示支援的外掛停住別人超過這個時間就提醒一次。 */
    private static final long LONG_BORROW_NANOS = 1_000_000_000L;

    /** 只有測試會改。 */
    long midwayLimit = MIDWAY_LIMIT_NANOS;
    private final GateConfig config;
    private final Consumer<String> reporter;
    private final ThreadControl threads;
    private final ThreadLocal<Slot<R>> slots = ThreadLocal.withInitial(Slot::new);
    private final Map<String, GateStats> stats = new ConcurrentHashMap<>();

    private final Mutex mutex = new Mutex();
    /** 正在執行區域、外掛程式碼，或在這裡等待的執行緒。 */
    private final List<Slot<R>> active = new ArrayList<>();
    private final ArrayDeque<Loan<R>> loans = new ArrayDeque<>();
    private final List<Thread> wakeups = new ArrayList<>();
    private volatile Slot<R> token;
    /** 權杖釋放過幾次。 */
    private long releases;
    /** 不是 null 時一定等於 token。 */
    private volatile Slot<R> exclusive;
    /** 要計時的人目前這次獨占，以及開始的時刻；不必計時的時候是 null。只在持有 mutex 時使用。 */
    private Slot<R> stopper;
    private long stopStart;
    /** 有人要求或持有獨占、權利還沒歸還，或關閉伺服器後有人卡死。為 false 時 checkOwned 不必做任何事。 */
    private volatile boolean busy;
    /** 正在等某個區域做完一步的人，見 {@link #letFinish}。期間預先要求獨占的人也不停住大家，只有 {@link #kept} 的區域繼續停著。 */
    private Slot<R> letting;
    /** 有幾個人的 {@link Slot#halfway} 不是空的。 */
    private int holding;
    /** 沒有獨占、只把權杖留到工作單位結束的人。不併入 busy，否則別人每個安全點都要搶 mutex。 */
    private volatile Slot<R> keeper;
    /** 正在輸出的診斷。 */
    private Thread reporting;
    private final Notice halfDone = new Notice();
    private final Notice stuckFollow = new Notice();
    private final Notice carriedLock = new Notice();
    private final Notice longBorrow = new Notice();
    private volatile boolean closed;
    /** 見 {@link #era}。只在持有 mutex 時修改。 */
    private volatile long era = 1L;
    /** 最近從叫醒到真正醒來平均要多久。 */
    private long wakeNanos;
    private long closedAt;
    private volatile boolean recordsOvertakes;

    /** @param reporter 接收診斷文字，由專用的執行緒呼叫，同時最多一次 */
    public PluginGate(GateConfig config, Consumer<String> reporter) {
        this(config, reporter, ThreadControl.SYSTEM);
    }

    PluginGate(GateConfig config, Consumer<String> reporter, ThreadControl threads) {
        this.config = config;
        this.reporter = reporter;
        this.threads = threads;
    }

    // ───── 區域執行緒 ─────

    /** 開始執行區域；有人要求或持有獨占時在這裡等。 */
    public void beginRegion(R region) {
        Slot<R> me = slots.get();
        if (region == null || me.region != null || me.call != null) {
            throw new IllegalStateException("不能開始執行 " + name(region) + "：" + describe(me));
        }
        mutex.lock();
        try {
            me.region = region;
            list(me);
            await(me, State.CLEAN, false);
        } finally {
            unlock();
        }
    }

    /** 開始計算目前的執行緒停住其他人多久。 */
    public void startStopCount() {
        Slot<R> me = slots.get();
        me.stoppedNanos = 0L;
        me.countsStops = true;
    }

    /** 不再計時。@return 從 {@link #startStopCount} 到現在，已經結束的獨占一共停住其他人多久 */
    public long endStopCount() {
        Slot<R> me = slots.get();
        me.countsStops = false;
        return me.stoppedNanos;
    }

    /** 目前的執行緒最後一次結束獨占的時刻；沒有過時沒有意義。 */
    public long releasedAt() {
        return slots.get().releasedAt;
    }

    /** 結束執行區域並歸還保留的權利，不會等待。外掛呼叫沒有成對時仍會全部歸還，然後丟出例外。 */
    public void endRegion() {
        Slot<R> me = slots.get();
        if (me.region == null) {
            throw new IllegalStateException("沒有在執行區域");
        }
        Call leaked = me.call;
        me.call = null;
        me.stop = null;
        mutex.lock();
        try {
            endUnit(me);
            me.region = null;
            unlist(me);
            settle();
        } finally {
            unlock();
        }
        if (leaked != null) {
            throw new IllegalStateException("區域結束時外掛 " + leaked.stats.plugin + " 的呼叫還沒結束");
        }
    }

    /**
     * 工作單位之間呼叫：歸還保留的權利，有人要求或持有獨占時在這裡等。回來之後，下一個要處理的東西可能已經
     * 被移走或搬到別的區域，必須重新確認。在外掛程式碼內呼叫不會有作用，因為外層的操作還沒做完。
     */
    public void safepoint() {
        Slot<R> holder = keeper;
        if (busy || holder != null && holder.thread == Thread.currentThread()) {
            safepointSlow();
        }
    }

    private void safepointSlow() {
        Slot<R> me = slots.get();
        if (me.region == null || me.call != null) {
            return;
        }
        mutex.lock();
        try {
            endUnit(me);
            await(me, State.CLEAN, false);
        } finally {
            unlock();
        }
    }

    /** 目前持有權杖的執行緒，沒有人持有時是 null。讀到之後隨時可能改變。 */
    Thread tokenThread() {
        Slot<R> holder = token;
        return holder == null ? null : holder.thread;
    }

    /** 這條執行緒是否已經持有權杖：持有時通知外掛不必等待。 */
    public boolean hasToken() {
        return token == slots.get();
    }

    boolean isClosed() {
        return closed;
    }

    /** 名單裡是否還有人在執行同一個區域。停在這個類別裡等待的不算。 */
    boolean anyRunning(List<Running<R>> running) {
        mutex.lock();
        try {
            for (Slot<R> slot : active) {
                for (Running<R> each : running) {
                    if (slot.state == State.RUNNING && slot.thread == each.thread() && slot.region == each.region()) {
                        return true;
                    }
                }
            }
            return false;
        } finally {
            unlock();
        }
    }

    /**
     * 工作單位開始之前先取得權杖，保留到單位結束，期間不會有別的外掛程式碼執行。給通知外掛之前就已經改了世界，或
     * 通知之後還有事件要觸發的流程使用，例如玩家加入與離線。
     *
     * <p>和 {@link #safepoint} 一樣是工作單位的邊界：會歸還前一個單位保留的權利，等待時不算做到一半，所以不能在操作
     * 中途呼叫，那時要用 {@link #keepToken}。在外掛程式碼內呼叫時已經持有權杖，不會另外保留。沒有在執行區域的執行緒
     * 沒有單位結束的時機可以歸還，所以什麼都不做。
     *
     * @return 是否等待過；等過就要重新確認對象還在、仍由目前的區域處理。關閉伺服器時可能放棄等待，沒有取得就回來
     */
    public boolean holdToken(String plugin) {
        return holdToken(plugin, 0L);
    }

    /** 和 {@link #holdToken(String)} 相同，但等超過 {@code limitNanos} 就放棄，見 {@link #keepToken(String, long)}。 */
    public boolean holdToken(String plugin, long limitNanos) {
        Slot<R> me = slots.get();
        if (me.region == null && me.call == null) {
            return false;
        }
        GateStats entry = entry(plugin);
        lock(me);
        try {
            if (me.call != null) {
                boolean waited = me.state == State.YIELDED && await(me, State.YIELDED, false);
                return waited | overtakenBeforeEnter(me);
            }
            endUnit(me);
            me.blame = entry;
            settle();
            if (stillMissed(me, limitNanos)) {
                return false;
            }
            boolean waited = !tokenFree();
            if (waited) {
                me.tokenLimit = limitNanos;
                await(me, State.CLAIMING, false);
                me.tokenLimit = 0L;
                rememberMiss(me);
            } else {
                token = me;
                progress(me);
            }
            if (token == me) {
                me.used = true;
                entry.holds.increment();
            }
            settle();
            return waited;
        } finally {
            unlock();
        }
    }

    /**
     * 工作單位中途先取得權杖，保留到單位結束。給還沒讀取狀態、但接下來會通知外掛的動作使用：之後的事件都不必再等，
     * 從讀取到寫回之間不會有別的外掛程式碼執行。
     *
     * <p>和 {@link #holdToken} 不同，不會結束前一段操作，也不歸還已經保留的權利；等待時和 {@link #enter} 一樣算停在
     * 通知外掛之前，別人可以存取目前的區域，對象被移到別的區域時也會接著取得獨占。已經持有權杖時立刻結束，在外掛
     * 程式碼內不會另外保留。沒有在執行區域的執行緒同樣什麼都不做，之後的事件會各自取得權杖。
     *
     * @return 是否等待過，或因為自己卡在鎖上而讓別人前進過；是的話要重新確認呼叫之前讀到的狀態。關閉伺服器時可能放棄
     *     等待，沒有取得就回來
     */
    public boolean keepToken(String plugin) {
        return keepToken(plugin, 0L);
    }

    /**
     * 和 {@link #keepToken(String)} 相同，但等權杖不超過 {@code limitNanos}，之後到工作單位結束為止，等別人停住的時間
     * 合計也不超過它。給不歸協調器管的外掛程式碼使用：別人可能正在等它做完某件事，協調器看不到這種關係，一直等下去就會卡死。
     *
     * <p>等不到權杖時沒有取得就回來，在持有的人放手之前也不再等：他可能在等這條執行緒做完很多件事，每一件都等到上限的話
     * 會停很久。等不到別人停住時 {@link #touchForeign} 丟出例外。別人已經取得獨占，或等待期間
     * 目前的區域被存取過時沒有上限：前者往下走會和它同時存取同一個區域，後者要有權利才能繼續處理被移走的對象。
     */
    public boolean keepToken(String plugin, long limitNanos) {
        Slot<R> me = slots.get();
        if (me.region == null && me.call == null) {
            return false;
        }
        if (token == me && (me.used || me.call != null)) {
            limit(me, limitNanos);
            return overtakenBeforeEnter(me);
        }
        GateStats entry = entry(plugin);
        lock(me);
        try {
            if (stillMissed(me, limitNanos)) {
                return overtakenBeforeEnter(me);
            }
            if (me.call == null) {
                startLimit(me, limitNanos);
            }
            me.tokenLimit = limitNanos;
            boolean waited = token != me && acquire(me, entry, false);
            me.tokenLimit = 0L;
            rememberMiss(me);
            if (mustFollow(me)) {
                followMoved(me, entry);
            }
            if (token == me && me.call == null) {
                me.blame = entry;
                me.used = true;
                entry.holds.increment();
                settle();
            }
            return waited | overtakenBeforeEnter(me);
        } finally {
            unlock();
        }
    }

    /**
     * 和 {@link #keepToken(String, long)} 相同，但只在權杖現在就拿得到時取得，不等待。給操作做到一半的呼叫者使用：等待
     * 期間別人可以存取目前的區域，而這個操作不會重新確認。
     *
     * @return 現在持有權杖
     */
    public boolean tryKeepToken(String plugin, long limitNanos) {
        Slot<R> me = slots.get();
        if (!me.listed) {
            return false;
        }
        GateStats entry = entry(plugin);
        lock(me);
        try {
            if (token != me) {
                if (me.state != State.RUNNING) {
                    return false;
                }
                if (tokenFree()) {
                    token = me;
                } else if (!reserving() && lends(token, me, false)) {
                    takeOver(me);
                } else {
                    return false;
                }
                progress(me);
            }
            limit(me, limitNanos);
            if (me.call == null && !me.used) {
                me.blame = entry;
                me.used = true;
                entry.holds.increment();
                settle();
            }
            return true;
        } finally {
            unlock();
        }
    }

    /**
     * 和 {@link #tryKeepToken} 相同，但權杖在別人手上時最多等 {@code waitNanos}。同樣用在操作做到一半的時候。
     *
     * <p>等待期間一直算執行中，就像這條執行緒剛好比較慢才走到這裡：別人不能取得獨占，所以不會有人存取目前的區域，之前確認過的
     * 東西都還算數。相對地，有人需要所有區域停住時就是在等這條執行緒，要立刻放棄；持有的人正在等這條執行緒手上的鎖時也一樣。
     * 協調器看不到的等待，例如持有的人等這個區域做完某件事，只能靠時間上限。
     */
    public Awaited awaitToken(String plugin, long limitNanos, long waitNanos) {
        Slot<R> me = slots.get();
        if (!me.listed) {
            return Awaited.GAVE_UP;
        }
        long start = threads.nanoTime();
        long nextProbe = start + config.probeNanos();
        long now = start;
        do {
            Slot<R> holder = token;
            if ((holder == null || holder.gaveWay) && tryKeepToken(plugin, limitNanos)) {
                return Awaited.KEPT;
            }
            lock(me);
            try {
                if (!mayAwait(me, now - nextProbe >= 0)) {
                    return Awaited.GAVE_UP;
                }
            } finally {
                unlock();
            }
            if (now - nextProbe >= 0) {
                nextProbe = now + config.probeNanos();
            }
            long left = waitNanos - (now - start);
            if (!threads.spin(new Awake(null, true), Math.min(left, config.spinNanos()))) {
                threads.park(Math.min(left, AWAIT_STEP_NANOS)); // 沒有排進名單，不會有人喚醒
            }
            now = threads.nanoTime();
        } while (now - start < waitNanos);
        return tryKeepToken(plugin, limitNanos) ? Awaited.KEPT : Awaited.TIMED_OUT;
    }

    private boolean mayAwait(Slot<R> me, boolean probe) {
        if (closed || me.state != State.RUNNING || exclusive != null || reserving()
            || token != null && token.state != State.RUNNING && token.state != State.AWAITING) {
            return false;
        }
        return !probe || !holderNeedsMyLock(me);
    }

    /** 這個工作單位已經保留了權利。因為自己卡在鎖上而暫時轉給別人時也算。 */
    public boolean isKept() {
        return slots.get().used;
    }

    /**
     * 提早歸還 {@link #keepToken} 保留的權杖，不等到工作單位結束。只能由取得它的人在那一段操作做完之後呼叫；取得之前
     * {@link #isKept} 就成立的話，更前面的操作還要靠它，不可以歸還。
     *
     * <p>用過獨占時維持原樣，核心剩下的步驟可能還會碰到別的區域。沒有持有，或還在外掛程式碼內時什麼都不做。
     */
    public void releaseToken() {
        Slot<R> me = slots.get();
        if (token != me || me.call != null || !me.used || me.abroad || exclusive == me) {
            return;
        }
        lock(me);
        try {
            me.used = false;
            leavePlugin(me);
            settle();
        } finally {
            unlock();
        }
        checkOwned();
    }

    /** 第幾段獨占，從 1 開始。獨占換人、放開，或有人被搶先時都會改變。之後用 {@link #isUnchanged} 比對。 */
    public long era() {
        return era;
    }

    /**
     * 讀到 {@code since} 時目前執行緒持有獨占，而且到現在都沒有人前進過：這段期間 {@link #touchForeign} 確認過的區域仍然可以存取，
     * 不必再問一次。關閉伺服器之後一律不成立：停住的人等太久會自己往下走，每次都要重新確認。
     */
    public boolean isUnchanged(long since) {
        return since == era && !closed;
    }

    /**
     * 目前執行緒持有獨占，而且其他人都停在可以讓別人存取的地方。到 {@link #era} 改變之前，讀取哪個區域都不必再用
     * {@link #touchForeign} 逐一確認。要移動或移除對象時仍然要，對方才會知道自己的區域被碰過。
     */
    public boolean reachesEveryone() {
        Slot<R> me = slots.get();
        lock(me);
        try {
            // 別人停著的區域也做到一半。他自己可能停在通知外掛之前，所以要另外看
            return exclusive == me && unfinished(me) == null && lenderAbroad(me) == null && holding == (me.halfway.isEmpty() ? 0 : 1);
        } finally {
            unlock();
        }
    }

    /** 這個工作單位到現在存取過幾個其他區域。只會增加，所以記住這個數字就能知道當時有哪些。 */
    int visitedCount() {
        return slots.get().visits.size();
    }

    /** 這個工作單位最早存取的 {@code count} 個其他區域，見 {@link #visitedCount}。 */
    List<R> visited(int count) {
        List<R> visits = slots.get().visits; // 只有自己會改
        return List.copyOf(visits.subList(0, Math.min(count, visits.size())));
    }

    /** 目前執行緒持有權杖期間，因為自己卡在鎖上而讓別人前進過幾次。只用來比較前後是否相同。 */
    public int overtakes() {
        return slots.get().overtakes;
    }

    /** 從現在起記錄每次轉走權杖時的呼叫堆疊，見 {@link #overtakenStacks}。只有鎖互相卡住時才會多花時間。 */
    public void recordOvertakes() {
        recordsOvertakes = true;
    }

    /** 這個工作單位裡，每次因為自己卡在鎖上而讓別人前進時的呼叫堆疊，由舊到新。 */
    public List<StackTraceElement[]> overtakenStacks() {
        return slots.get().overtaken;
    }

    /** {@code holder} 正卡在鎖上，或就是目前的執行緒。 */
    private void overtake(Slot<R> holder) {
        if (recordsOvertakes) {
            holder.overtaken.add(threads.stack(holder.thread)); // 它拿到鎖之後才會讀，讀得到
        }
        holder.overtakes++;
        era++;
    }

    /**
     * 換掉這個工作單位還可以等別人停住多久，見 {@link #keepToken(String, long)}。
     *
     * @return 原本剩下多久；做完要換回來
     */
    long replaceLimit(long limitNanos) {
        Slot<R> me = slots.get();
        long previous = me.limit;
        startLimit(me, limitNanos);
        return previous;
    }

    /** 這個工作單位有上限而剩下不到 {@code limitNanos} 時，換成這麼久。 */
    void extendLimit(long limitNanos) {
        Slot<R> me = slots.get();
        if (me.limit != 0L && me.limit < limitNanos) {
            startLimit(me, limitNanos);
        }
    }

    private void limit(Slot<R> me, long limitNanos) {
        if (me.call == null && me.limit == 0L) {
            startLimit(me, limitNanos);
        }
    }

    /** 別人可能早就被排隊的外掛停住，那段時間不算在現在的外掛身上。 */
    private void startLimit(Slot<R> me, long limitNanos) {
        if (me.limit == 0L && limitNanos != 0L) {
            restartBorrow(me);
        }
        me.limit = limitNanos;
    }

    private void restartBorrow(Slot<?> me) {
        me.abroadSince = threads.nanoTime();
        me.reportedLong = false;
    }

    private void goAbroad(Slot<?> me) {
        if (!me.abroad) {
            restartBorrow(me);
            me.abroad = true;
        }
    }

    // ───── 標示支援的外掛停下來等別人 ─────

    /**
     * 外掛即將停下來等別的執行緒做完一件事。到 {@link #tryEndWait} 為止，別人可以先拿走手上的權利，那件事可能要靠這些權利才做得完。
     * 只有真的有人在等，而且兩邊都等得夠久時才會發生。
     *
     * <p>核心做到一半時（{@code midway}），例如漏斗正要搬動物品，別人不可以存取目前的區域：核心可能暫時改過數量，之後會寫回去。要存取的人
     * 等它做完；太久的話，可能就是它在等那個人，照其他停在操作中途的情況丟出例外。
     *
     * <p>期間不可以執行任何外掛的程式碼，也不可以呼叫這個類別的其他方法，{@link #isAsked} 與 {@link #yieldExclusive()} 除外。
     *
     * @param sinceNanos 從什麼時候開始等
     * @param patienceNanos 等多久之後才讓別人先走
     * @param midway 核心的操作做到一半
     * @return 是否成立。沒有在執行區域時不成立。呼叫者要先確認外層沒有排隊的外掛：它在 Paper 上停下來時，整個主執行緒也停著
     */
    public boolean beginWait(long sinceNanos, long patienceNanos, boolean midway) {
        return beginWait(sinceNanos, patienceNanos, midway, List.of());
    }

    /**
     * 和 {@link #beginWait(long, long, boolean)} 相同，但核心也在別的區域做到一半：外掛存取 {@code abroad} 時，核心在那裡觸發了事件，而事件裡的
     * 外掛停下來等。到等待結束並拿回獨占為止，那些區域不會往前走，別人也不可以存取；等的正好是它們的話會等不到。
     *
     * <p>最後拿不回獨占的話，核心還是會把剩下的步驟做完，所以那些區域一直停到工作單位結束，或停到下一次等待：那時由新的 {@code abroad} 決定。
     */
    public boolean beginWait(long sinceNanos, long patienceNanos, boolean midway, Collection<? extends R> abroad) {
        Slot<R> me = slots.get();
        if (me.region == null) {
            return false;
        }
        lock(me); // 結束時不會再確認堆疊，所以這裡一定要先確認
        try {
            // 剛從鎖上醒來時，權利可能還在別人手上
            me.gaveToken = me.state == State.YIELDED;
            me.state = State.AWAITING;
            me.awaitSince = sinceNanos;
            me.awaitPatience = patienceNanos;
            me.midway = midway || !abroad.isEmpty();
            boolean held = !me.halfway.isEmpty(); // 上一次等待沒有拿回獨占，一直停到現在
            holdHalfway(me, abroad);
            me.gaveWay = false;
            me.gaveExclusive = false;
            me.asked = false;
            me.touchedBefore = me.touched;
            me.touched = false;
            progress(me);
            if (held) {
                settle();
            }
            return true;
        } finally {
            unlock();
        }
    }

    /** 在 {@link #beginWait} 之後呼叫：別人需要這條執行緒手上的獨占，要先收掉只有自己能收的東西，再呼叫 {@link #yieldExclusive()}。 */
    public boolean isAsked() {
        return slots.get().asked;
    }

    /** 這次等待放掉過獨占，{@link #endWait} 會拿回來。 */
    boolean gaveExclusive() {
        return slots.get().gaveExclusive;
    }

    /** 放掉獨占，讓其他區域往前走。權杖等到有人要用才會轉走。 */
    public void yieldExclusive() {
        Slot<R> me = slots.get();
        mutex.lock();
        try {
            me.asked = false;
            if (me.state == State.AWAITING && exclusive == me) {
                noteGivenAway(me);
                me.gaveExclusive = true;
                me.abroad = false;
                resumeOthers();
                settle();
            }
        } finally {
            unlock();
        }
    }

    /**
     * 外掛停下來等的事情結束了，或不再等。沒有人前進過就回到執行中。
     *
     * @return 結束了；{@code false} 時要接著呼叫 {@link #endWait}
     */
    public boolean tryEndWait() {
        Slot<R> me = slots.get();
        mutex.lock();
        try {
            if (needsToken(me) || exclusive != null && exclusive != me || kept(me)) {
                return false;
            }
            me.state = State.RUNNING;
            me.touched = me.touchedBefore;
            progress(me);
            release(me);
            return true;
        } finally {
            unlock();
        }
    }

    /**
     * {@link #tryEndWait} 不成立時呼叫。別人正在存取目前的區域時等他歸還；手上的權利給過別人就先拿回來，核心剩下的步驟還要靠它；
     * 區域被存取過，或原本有獨占時，接著取得獨占並保留到工作單位結束，和 {@link #keepToken} 相同。
     *
     * <p>只是拿回權杖時最多等 {@code limitNanos}，不然拿著它的人又在等這個區域的話會一直等下去；等不到就當成歸還了。等別人停住也一樣。
     * 原本就有獨占的由 {@code patience} 決定：外掛可能從別的區域拿走了東西，回來之後才要放回去，別人只是忙碌時不可以放棄。
     *
     * <p>回來之後要重新確認先前讀到的狀態。自己的區域被存取過，或失去過權利時，{@link #overtakes} 也會增加。
     */
    public void endWait(String plugin, long limitNanos, Patience<R> patience) {
        Slot<R> me = slots.get();
        GateStats entry = entry(plugin);
        mutex.lock();
        long limit = me.limit;
        Patience<R> outer = me.patience;
        boolean kept = me.used;
        boolean inside = me.call != null; // 事件的監聽者裡也有排隊的外掛，整個事件都要有權杖
        try {
            me.tokenLimit = inside ? 0L : limitNanos;
            me.patience = me.gaveExclusive ? patience : outer;
            await(me, State.RETURNING, false);
            if (!needsToken(me)) {
                return;
            }
            if (!me.gaveToken && !me.gaveExclusive) {
                overtake(me);
            }
            if (token == me) {
                me.limit = me.gaveExclusive || (kept || inside) && limit == 0L ? 0L : limitNanos; // 核心沒有上限地保留的，照樣沒有上限
                if ((me.touched || me.gaveExclusive) && exclusive != me) {
                    followMoved(me, entry, State.RETURNING);
                }
            }
            if (token == me) {
                if (me.blame == null) {
                    me.blame = entry;
                }
                if (!inside) {
                    me.used = true;
                    limit = kept ? limit : limitNanos;
                }
            } else if (!inside) {
                me.used = false;
                leavePlugin(me); // 不再需要，轉走的紀錄要跳過這條執行緒
            }
            settle();
        } finally {
            me.tokenLimit = 0L;
            me.limit = limit;
            me.patience = outer;
            me.touched |= me.touchedBefore;
            restore(me);
            release(me);
            unlock();
        }
    }

    /** 核心做到一半的區域一直停著，沒有別人存取過，所以拿回獨占就能繼續；把獨占讓出來的人在別的區域做到一半時也一樣。 */
    private void restore(Slot<R> me) {
        if (exclusive == me && !me.halfway.isEmpty()) {
            goAbroad(me);
            for (R region : me.halfway) {
                me.visit(region);
                declare(me, region);
            }
        }
    }

    /** 等完了，而且拿回了獨占：{@link Slot#halfway} 的區域改由獨占停著。沒有拿回來的話要繼續停著，核心還沒做完。 */
    private void release(Slot<R> me) {
        if (exclusive == me && !me.halfway.isEmpty()) {
            holdHalfway(me, List.of());
            settle();
        }
    }

    /** 之後要呼叫 {@link #settle}，原本停著的區域才會往前走。 */
    private void holdHalfway(Slot<R> me, Collection<? extends R> regions) {
        holding -= me.halfway.isEmpty() ? 0 : 1;
        me.halfway.clear();
        me.halfway.addAll(regions);
        holding += me.halfway.isEmpty() ? 0 : 1;
    }

    // ───── 外掛程式碼 ─────

    /** 和 {@link #enter(String, Object)} 相同，但沒有提供診斷用的原因。 */
    public boolean enter(String plugin) {
        return enter(plugin, null);
    }

    /**
     * 呼叫排隊等級的外掛之前取得權杖，可重入。沒有在執行區域的執行緒，最外層的進出就是一個工作單位。
     *
     * <p>等待期間別的外掛可能存取目前的區域。對象被移到別的區域時，這裡會接著取得獨占並保留到工作單位結束，所以仍然
     * 可以存取；呼叫者要重新確認它還在不在，以及先前讀到的數值有沒有變。只有和鎖互相卡住時可能無法跟過去，所以
     * 對象不屬於目前區域時，仍要先通過擁有權檢查。
     *
     * @param cause 呼叫的原因，通常是事件，只在診斷時顯示類別名稱
     * <p>持有權杖期間不會有別的外掛程式碼執行，只有一種例外：自己卡在鎖上，而鎖在別人手上。這時只能讓對方先走，
     * 從鎖上醒來到下一次呼叫這個類別之前，兩邊可能同時在執行外掛程式碼。協調器擋不住，外掛要避免拿著鎖觸發事件。
     *
     * @return 等待期間是否可能有別的外掛程式碼執行過，或從上次回報到現在，曾因為自己卡在鎖上而讓別人前進過；
     *     都沒有時是 false
     */
    public boolean enter(String plugin, Object cause) {
        return enter(plugin, cause, false);
    }

    public void exit() {
        exit(false, threads.nanoTime());
    }

    /** 和 {@link #exit()} 相同，時間由呼叫者提供。 */
    void exit(long now) {
        exit(false, now);
    }

    /** 最近一次進出外掛或等待結束的時間。剛 {@link #enter} 之後就是這次呼叫開始的時間，不必為了同一刻再讀一次。 */
    long clock() {
        return slots.get().callStart;
    }

    /**
     * 已經在外掛程式碼內、也持有權杖時，換成另一個外掛執行。結果和 {@link #enter} 相同，但一定不必等待，時間由呼叫者提供。
     * 一個事件常有好幾個外掛監聽，每個都只執行幾十奈秒，各自讀好幾次時間會比外掛本身還久。
     *
     * @param now 現在的時間，可以是剛才 {@link #exitNested} 用過的同一個值
     * @return {@code false} 代表什麼都沒有做，要改用 {@link #enter}：權杖不在手上，或別人前進過、要告訴呼叫者
     */
    boolean enterNested(String plugin, long now) {
        Slot<R> me = slots.get();
        Call caller = me.call;
        if (token != me || caller == null || caller.seenByEnter != me.overtakes) {
            return false;
        }
        GateStats entry = entry(plugin);
        chargeRun(me, now);
        me.call = new Call(entry, false, caller, me.overtakes);
        me.blame = entry;
        entry.calls++;
        return true;
    }

    /**
     * 結束一次 {@link #enterNested}。
     *
     * @return 沒有等待過，下一個外掛可以接著從 {@code now} 開始算
     */
    boolean exitNested(long now) {
        Slot<R> me = slots.get();
        Call call = me.call;
        if (call == null || call.outer == null || call.exclusive) {
            throw new IllegalStateException("沒有對應的 enterNested");
        }
        chargeRun(me, now);
        me.call = call.outer;
        me.blame = call.outer.payer;
        if (me.listed) {
            checkOwned();
        }
        return me.callStart == now;
    }

    /**
     * 持有權杖的外掛執行到一半，換成不必排隊的外掛執行：只改統計算在誰身上，權利與重新確認的狀態都不變。
     *
     * @return {@code false} 代表權杖不在手上，什麼都沒有做
     */
    boolean beginAside(String plugin, long now) {
        Slot<R> me = slots.get();
        if (token != me || me.call == null) {
            return false;
        }
        chargeRun(me, now);
        GateStats entry = entry(plugin);
        me.call.payer = entry;
        me.blame = entry;
        entry.calls++;
        return true;
    }

    /** 結束一次 {@link #beginAside}。 */
    void endAside(long now) {
        Slot<R> me = slots.get();
        chargeRun(me, now);
        if (me.call != null) {
            me.call.payer = me.call.stats;
            me.blame = me.call.stats;
        }
    }

    /**
     * 執行外掛之前先取得獨占。只能在工作單位開始之前呼叫：等待期間別人可以存取目前的區域，回來後要重新確認
     * 對象還在。已經在外掛程式碼內時和 {@link #enter} 相同。
     *
     * <p>有人要求期間，其他區域都不會開始新的工作單位。在區域內呼叫的人自己也要先通過 {@link #safepoint} 才能再要求，
     * 所以其他區域輪得到；沒有在執行區域的執行緒不受這個限制，不可以有好幾條連續不斷地要求，否則其他區域會一直等。
     */
    public void enterExclusive(String plugin) {
        enter(plugin, null, true);
    }

    public void exitExclusive() {
        exit(true, threads.nanoTime());
    }

    /** 和 {@link #exitExclusive()} 相同，時間由呼叫者提供。 */
    void exitExclusive(long now) {
        exit(true, now);
    }

    /**
     * 先取得獨占並保留到工作單位結束，但其他人一直不停住時可以放棄。和 {@link #enterExclusive} 一樣只能在工作單位開始之前呼叫；
     * 取得之後要接著呼叫它，沒有在執行區域的執行緒才會在離開時歸還。
     *
     * <p>別人已經取得獨占時不會放棄：他可能正在存取這條執行緒的區域。
     *
     * @return 是否取得；放棄或正在關閉伺服器時是 false，和沒有呼叫過相同
     */
    boolean reserve(String plugin, Patience<R> patience) {
        Slot<R> me = slots.get();
        GateStats entry = entry(plugin);
        lock(me);
        long limit = me.limit;
        me.limit = 0L;
        me.patience = patience;
        try {
            if (token != me) {
                acquire(me, entry, me.call == null);
            }
            if (token == me && exclusive != me) {
                if (me.call == null) {
                    me.blame = entry;
                }
                borrow(me, false);
            }
            if (exclusive == me) {
                me.used = true;
                return true;
            }
            if (me.call == null) { // 等待途中可能接手了卡在我的鎖上的人的權利，不還的話他要等到這個工作單位結束
                if (me.region == null) {
                    endUnit(me);
                    unlist(me);
                } else if (token == me) {
                    leavePlugin(me);
                }
                settle();
            }
            return false;
        } finally {
            me.patience = null;
            me.limit = limit;
            unlock();
        }
    }

    private GateStats entry(String plugin) {
        GateStats entry = stats.get(plugin);
        return entry != null ? entry : stats.computeIfAbsent(plugin, GateStats::new);
    }

    private boolean enter(String plugin, Object cause, boolean reserve) {
        Slot<R> me = slots.get();
        GateStats entry = entry(plugin);
        if (me.call == null) {
            me.cause = cause;
        }
        boolean waited = false;
        if (token != me) {
            lock(me);
            long limit = me.limit;
            me.limit = 0L; // 沒有權杖就不可以執行排隊的外掛
            try {
                waited = acquire(me, entry, reserve);
                if (mustFollow(me)) {
                    followMoved(me, entry);
                }
            } finally {
                me.limit = limit;
                unlock();
            }
        }
        waited |= overtakenBeforeEnter(me);
        long now = threads.nanoTime();
        chargeRun(me, now);
        if (me.call == null) {
            me.stop = entry.plugin.equals(TickStops.OWNER) ? entry : null;
        }
        me.call = new Call(entry, reserve, me.call, me.overtakes);
        me.blame = entry;
        entry.calls++;
        return waited;
    }

    /** 進入外掛之前要告訴呼叫者的：從上次回報到現在有沒有人前進過。 */
    private static boolean overtakenBeforeEnter(Slot<?> me) {
        Call caller = me.call == null ? me.unit : me.call;
        int seen = caller.seenByEnter;
        caller.seenByEnter = me.overtakes;
        return caller.seenByEnter != seen;
    }

    private boolean acquire(Slot<R> me, GateStats entry, boolean reserve) {
        if (me.state == State.YIELDED) {
            return await(me, State.YIELDED, false);
        }
        boolean waited = false;
        if (!me.listed) {
            list(me);
            if (!reserve) {
                waited = await(me, State.CLEAN, false);
            }
        }
        if (!reserve && token == null) {
            token = me;
            progress(me);
            return waited;
        }
        me.blame = entry;
        long start = threads.nanoTime();
        waited |= await(me, reserve ? State.RESERVING : State.QUEUED, false);
        if (reserve) {
            entry.reserves.increment();
            entry.reserveWaitNanos.add(threads.nanoTime() - start);
        }
        return waited;
    }

    /** 處理函式中途，或已經有權利要保留到單位結束時不可以跟過去：那會先放開獨占，之前看到的世界就會改變。 */
    private boolean mustFollow(Slot<R> me) {
        return me.touched && me.call == null && !me.used;
    }

    /**
     * 等權杖時自己的區域被存取過：對象可能被移到別的區域，核心剩下的步驟要有獨占才能繼續處理它。
     *
     * <p>卡在鎖上的執行緒也算停住，但它正在執行的區域還是不能碰，而對象可能就在那裡。這時還沒執行任何外掛程式碼，
     * 可以先把權杖交給拿著鎖的人，等他做完再重新排隊。
     */
    private void followMoved(Slot<R> me, GateStats entry) {
        followMoved(me, entry, State.QUEUED);
    }

    /** @param returning 要先讓別人走的時候停在哪個狀態；核心做到一半的話，不可以讓別人存取我的區域 */
    private void followMoved(Slot<R> me, GateStats entry, State returning) {
        me.blame = entry;
        entry.followBorrows.increment();
        // 每一輪都可能換成別人卡在別的鎖上，所以要有上限，不能等到完全沒有
        for (int round = 0; token == me; round++) {
            Slot<R> blocked = lenderAbroad(me);
            if (blocked == null) {
                if (exclusive != me) {
                    borrow(me, round > 0);
                    if (exclusive != me) {
                        return;
                    }
                }
                me.used = true;
                goAbroad(me);
                blocked = unfinished(me);
                if (blocked == null) {
                    return;
                }
            }
            Slot<R> other = blocked;
            Slot<R> owner = lockHolder(other);
            // 權利是因為鎖循環轉來的時候，要還給原本的人，不能再交給別人
            if (round == MAX_FOLLOW_ROUNDS || !loans.isEmpty() || owner != null && (owner.state != State.QUEUED || kept(owner))) {
                entry.stuckFollows.increment();
                if (owner == null) {
                    stuckFollow.report(me, " 等權杖時區域被別人存取過，但 ", other, " 停在操作中途，不能存取它的區域；它在等別人往前走");
                } else {
                    stuckFollow.report(me, " 等權杖時區域被別人存取過，但 ", other, " 停在操作中途，不能存取它的區域；它在等 ", owner,
                        " 手上的鎖（", other.thread, "）");
                }
                return;
            }
            me.used = false;
            me.abroad = false;
            resumeOthers();
            forgetDeclared(me);
            entry.advances.increment();
            if (owner != null) {
                token = owner;
                owner.state = State.RUNNING;
                signal(owner);
                await(me, returning, false);
            }
        }
    }

    /** 做到一半，卻不是停在通知外掛之前的其他執行緒。 */
    private Slot<R> unfinished(Slot<R> me) {
        for (Slot<R> slot : active) {
            if (slot != me && slot.state.midOperation() && !slot.open()) {
                return slot;
            }
        }
        return null;
    }

    /** 直接或間接擋住 {@code slot} 的鎖，最後是誰拿著；沒有在等鎖或擁有者不歸這裡管時是 null。 */
    private Slot<R> lockHolder(Slot<R> slot) {
        Slot<R> holder = null;
        long id = slot.thread.threadId();
        for (int i = 0; i < active.size() && (id = threads.lockOwner(id)) != ThreadControl.NO_OWNER; i++) {
            for (Slot<R> each : active) {
                if (each.thread.threadId() == id) {
                    holder = each;
                }
            }
        }
        return holder;
    }

    /** 等其他執行緒停住後取得獨占，期間保留權杖，所以沒有別的外掛程式碼會執行。 */
    private void borrow(Slot<R> me, boolean probe) {
        long start = threads.nanoTime();
        resumeOthers();
        forgetDeclared(me);
        await(me, State.BORROWING, probe);
        me.blame.borrows.increment();
        me.blame.borrowWaitNanos.add(threads.nanoTime() - start);
    }

    private void exit(boolean reserve, long now) {
        Slot<R> me = slots.get();
        Call call = me.call;
        if (call == null) {
            throw new IllegalStateException("沒有對應的 enter");
        }
        chargeRun(me, now);
        me.call = call.outer;
        if (me.call != null) {
            me.blame = me.call.payer;
        } else {
            me.cause = null;
            me.stop = null;
            // 權利留到工作單位結束時，這次呼叫結束不會改變任何人能不能往前走，不必搶 mutex；關閉伺服器時要記下有進展
            if (me.region == null || !me.used || closed) {
                mutex.lock();
                try {
                    if (me.region == null) {
                        endUnit(me);
                        unlist(me);
                    } else {
                        leavePlugin(me);
                    }
                    settle();
                } finally {
                    unlock();
                }
            }
        }
        if (me.listed) {
            checkOwned();
        }
        if (call.exclusive != reserve) {
            throw new IllegalStateException("外掛 " + call.stats.plugin + " 的進入與離開方式不同");
        }
    }

    /**
     * 讀取會被各區域隨時改動的全伺服器資料之前呼叫，例如世界的實體清單。取得獨占，之後到工作單位結束為止，其他區域都
     * 不再前進。只在持有權杖時才會變動的資料，或結果只有目前區域的對象時不需要。
     *
     * @return 和 {@link #touchForeign} 相同
     * @throws CrossRegionConflictException 和 {@link #touchForeign} 相同
     */
    public boolean touchGlobal() {
        return touchForeign(null);
    }

    /**
     * 外掛程式碼存取 {@code target} 之前呼叫；null 表示那個位置還沒有區域。必要時取得獨占。等待期間位置可能換到別的
     * 區域，回來後要重新查詢，不同就再呼叫一次。
     *
     * @return 從這一層外掛呼叫上次得知到現在，是否又有其他執行緒前進過；只有自己或對方曾經卡在鎖上才會發生。是的話，
     *     先前讀到的<b>所有</b>其他區域的狀態都可能已經改變，不只是 {@code target}，要重新確認對象還在。每次只回報
     *     一次，不可以丟掉
     * @throws CrossRegionConflictException 對方卡在鎖上，或伺服器正在關閉
     */
    public boolean touchForeign(R target) {
        Slot<R> me = slots.get();
        if (me.call == null && !me.used) {
            throw new IllegalStateException("只有外掛程式碼可以要求存取其他區域");
        }
        if (isDeclared(me, target)) {
            return overtakenBeforeTouch(me);
        }
        lock(me);
        try {
            if (me.state == State.YIELDED) {
                await(me, State.YIELDED, false);
            }
            if (target != null && target == me.region) {
                return overtakenBeforeTouch(me);
            }
            if (token == me && exclusive != me) {
                borrow(me, false);
            }
            boolean advanced = false;
            long midwayUntil = 0L;
            while (exclusive == me) {
                Slot<R> other = lenderAbroad(me);
                if (other != null) {
                    throw conflict(me, target, other + " 用獨占在別的區域做到一半");
                }
                other = operating(target, me);
                if (other == null) {
                    break;
                }
                if (other.state == State.AWAITING && !closed && (midwayUntil == 0L || midwayUntil - threads.nanoTime() > 0L)) {
                    try {
                        midwayUntil = letFinish(me, target, midwayUntil);
                        borrow(me, false);
                    } finally {
                        endLetting(me);
                    }
                    continue;
                }
                boolean returning = other.state == State.YIELDED || other.state == State.RETURNING && needsToken(other);
                if (returning || advanced || other.state == State.AWAITING) {
                    throw conflict(me, target, other + (returning ? " 正在等別人歸還" : other.state == State.AWAITING ? " 停下來等別人，一直沒有做完" : " 卡在鎖上"));
                }
                // 取得獨占時它卡在鎖上，現在可能已經醒來：放開獨占，讓它走到下一個可以停的地方
                me.blame.advances.increment();
                overtake(me);
                letting = me; // 其他存取過的區域不可以跟著往前走
                boolean visited = me.visited.remove(other.region);
                try {
                    borrow(me, true);
                } finally {
                    if (visited) {
                        me.visited.add(other.region);
                    }
                    endLetting(me);
                }
                advanced = true;
            }
            if (exclusive != me) {
                throw conflict(me, target, closed ? "伺服器正在關閉" : "其他區域一直沒有停住");
            }
            markTouched(target);
            if (target != null) {
                me.visit(target);
            }
            me.used = true;
            goAbroad(me);
            declare(me, target);
            // 沒有等待就成功時也算有進展，否則關閉伺服器時別人仍當它卡死而不等它
            progress(me);
            settle();
            return overtakenBeforeTouch(me);
        } finally {
            unlock();
        }
    }

    /** 放掉獨占又重新取得之後呼叫。期間 {@link #letting} 讓存取過的區域一直停著，所以要等重新停住大家才可以清掉。 */
    private void endLetting(Slot<R> me) {
        letting = null;
        if (exclusive != me) {
            holdHalfway(me, me.visited); // 放棄了，但核心可能還要在那些區域把剩下的步驟做完
        }
        settle();
    }

    /**
     * {@code target} 裡核心做到一半，而外掛停下來等別人：放掉獨占讓所有區域照常執行，等它離開這一步。它等的可能是第三個區域或全域的工作，
     * 繼續停住大家的話永遠等不到。權杖還在手上，所以不會有別的排隊的外掛插進來；要到時間還沒做完，由呼叫者決定。
     *
     * <p>自己存取過的區域不放開：外層的核心操作可能正在那裡做到一半，例如那裡的漏斗觸發了事件，而事件又要存取 {@code target}。它等的正好
     * 是那些區域時，會等到時間用完。呼叫者重新取得獨占之後才清掉 {@link #letting}。
     *
     * @param until 等到什麼時候，0 代表還沒開始計時
     * @return 等到什麼時候
     */
    private long letFinish(Slot<R> me, R target, long until) {
        long start = threads.nanoTime();
        boolean limited = me.call == null && me.limit != 0L;
        long end = until == 0L ? start + (limited ? Math.min(me.limit, midwayLimit) : midwayLimit) : until;
        boolean interrupted = false;
        me.blame.advances.increment();
        overtake(me);
        resumeOthers();
        forgetDeclared(me);
        letting = me;
        settle();
        try {
            for (Slot<R> other = operating(target, me); other != null && other.state == State.AWAITING && !closed && end - threads.nanoTime() > 0L;
                 other = operating(target, me)) {
                unlock();
                try {
                    threads.park(AWAIT_STEP_NANOS);
                } finally {
                    mutex.lock();
                }
                interrupted |= Thread.interrupted();
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (limited) {
            me.limit = Math.max(1L, me.limit - (threads.nanoTime() - start));
        }
        return end;
    }

    /**
     * 這次獨占期間已經確認過 {@code target}，答案不會變，不必再查一次。其他人都停住，所以能改變答案的只有兩種情況：自己失去
     * 獨占（由自己清掉，被轉走時 {@code overtakes} 會增加），或自己卡在鎖上讓別人前進（同樣會增加）。
     */
    private boolean isDeclared(Slot<R> me, R target) {
        return exclusive == me && me.declaredAt == me.overtakes && !closed && (target == null || me.declared.contains(target));
    }

    /** 持有 mutex、剛確認可以存取時呼叫。 */
    private void declare(Slot<R> me, R target) {
        if (me.declaredAt != me.overtakes) {
            me.declared.clear();
            me.declaredAt = me.overtakes;
        }
        if (target != null) {
            me.declared.add(target);
        }
    }

    private static void forgetDeclared(Slot<?> me) {
        if (me.declaredAt != NOT_DECLARED) {
            me.declared.clear();
            me.declaredAt = NOT_DECLARED;
        }
    }

    private static boolean overtakenBeforeTouch(Slot<?> me) {
        Call caller = me.call == null ? me.unit : me.call;
        int seen = caller.seenByTouch;
        caller.seenByTouch = me.overtakes;
        return caller.seenByTouch != seen;
    }

    /**
     * 核心檢查擁有權時呼叫：別人持有獨占時等歸還。可以在操作中途呼叫，不會丟出例外。沒有在執行區域或外掛程式碼的
     * 執行緒直接略過：它本來就不擁有任何區域，而獨占者可能正在等它做完工作。
     */
    public void checkOwned() {
        if (busy) {
            checkOwnedSlow();
        }
    }

    private void checkOwnedSlow() {
        Slot<R> holder = exclusive;
        Slot<R> me = slots.get();
        if (!me.listed) {
            return;
        }
        // 別人只會在自己卡在鎖上時改成 YIELDED，而且改完才會放掉那把鎖，所以這裡讀得到。kept 的區域在那之前就已經停住
        if (holder == me || holder == null && me.state != State.YIELDED) {
            return;
        }
        lock(me);
        try {
            if (me.state == State.YIELDED) {
                await(me, State.YIELDED, false);
            } else if (exclusive != null && exclusive != me) {
                await(me, State.HELD, me.state == State.HELD);
            }
        } finally {
            unlock();
        }
    }

    /**
     * 目前執行緒現在能不能讀寫 {@code target}；null 表示那個位置還沒有區域。給核心的擁有權判斷用，不等待、
     * 不丟例外，也不改變權利；回答可以時，會記下那個區域被存取過。會讀寫世界的檢查要先呼叫 {@link #checkOwned}，因為自己的區域一律回答可以。
     *
     * <p>還沒用 {@link #touchForeign} 宣告過，對其他區域一律回答不可以：沒有宣告就去碰，權利轉走時對方會進到同一區。
     * 回答之後若等過鎖，權利可能已經轉給別人，要重新查。這裡也不會告知別人前進過，那要看 {@link #touchForeign}。
     */
    public boolean mayAccess(R target) {
        Slot<R> me = slots.get();
        if (target != null && target == me.region) {
            return true;
        }
        if (exclusive != me) {
            return false;
        }
        if (isDeclared(me, target)) {
            return true;
        }
        lock(me);
        try {
            // 借出者可能在別的區域做到一半，而我只恢復了自己做到一半的區域，見 restore
            if (exclusive != me || !me.abroad || lenderAbroad(me) != null || operating(target, me) != null) {
                return false;
            }
            markTouched(target);
            if (target != null) {
                me.visit(target); // 停住大家之後才出現的區域沒有宣告過
            }
            if (me.declaredAt == me.overtakes) {
                declare(me, target); // 只在宣告過之後才記，沒有宣告的人不能靠這裡跳過檢查
            }
            return true;
        } finally {
            unlock();
        }
    }

    /**
     * 目前執行緒是否持有獨占，包含外掛程式碼結束後到工作單位結束前的保留期間。只供診斷：獨占可能是借來的，
     * 借出者還在別的區域做到一半，所以不可以拿來判斷擁有權，要用 {@link #mayAccess}。
     */
    public boolean isExclusive() {
        Slot<R> holder = exclusive;
        return holder != null && holder.thread == Thread.currentThread();
    }

    /**
     * 關閉伺服器。照常排隊，但之後每次等待最多持續一段寬限時間，超過就放棄，而且不再等那條卡住的執行緒：
     * {@code enter} 不保證拿到權杖，{@code touchForeign} 拿不到獨占就丟出例外。
     */
    public void close() {
        mutex.lock();
        try {
            if (!closed) {
                closed = true;
                closedAt = threads.nanoTime();
                for (Slot<R> slot : active) {
                    slot.progressAt = closedAt;
                    signal(slot);
                }
            }
        } finally {
            unlock();
        }
    }

    /**
     * 可能從外掛很深的地方呼叫時，用這個代替直接上鎖。離開外掛與結束區域的那幾處和進入時在同一層，那時已經確認過，不可以再丟出
     * 例外，所以直接上鎖。
     */
    private void lock(Slot<R> me) {
        StackRoom.ensure(++me.turns);
        mutex.lock();
    }

    /** 喚醒要呼叫作業系統，等放掉 mutex 才做，免得醒來的人又卡在 mutex 上。 */
    private void unlock() {
        if (wakeups.isEmpty()) {
            mutex.unlock();
            return;
        }
        Thread[] woken = wakeups.toArray(new Thread[0]);
        wakeups.clear();
        mutex.unlock();
        for (Thread thread : woken) {
            threads.unpark(thread);
        }
    }

    // ───── 以下都要持有 mutex ─────

    private void list(Slot<R> me) {
        me.listed = true;
        me.state = State.RUNNING;
        active.add(me);
        progress(me);
    }

    private void unlist(Slot<R> me) {
        me.listed = false;
        me.state = State.RUNNING;
        active.remove(me);
    }

    /** 最外層外掛程式碼結束。需要保留的權利留到工作單位結束。 */
    private void leavePlugin(Slot<R> me) {
        progress(me);
        if (!me.used) {
            for (Loan<R> loan : loans) {
                loan.fromDone |= loan.from == me;
                loan.toDone |= loan.to == me;
            }
            if (token == me && (loans.isEmpty() || loans.peek().toDone)) {
                handDown();
            }
            if (token != me) {
                me.state = exclusive == null ? State.RUNNING : State.HELD;
            }
        }
    }

    private void endUnit(Slot<R> me) {
        progress(me);
        me.limit = 0L;
        forgetDeclared(me);
        me.used = false;
        me.abroad = false;
        me.touched = false;
        if (!me.visits.isEmpty()) {
            me.visited.clear();
            me.visits.clear();
        }
        if (!me.halfway.isEmpty()) {
            holdHalfway(me, List.of()); // 呼叫的一方接著都會 settle
        }
        me.overtaken.clear();
        me.unit.seenByTouch = me.overtakes;
        me.unit.seenByEnter = me.overtakes;
        for (Loan<R> loan : loans) {
            loan.fromDone |= loan.from == me;
            loan.toDone |= loan.to == me;
        }
        if (token == me) {
            handDown();
        }
    }

    private void giveExclusive(Slot<R> next) {
        if (exclusive != next) {
            exclusive = next;
            era++;
        }
    }

    private void stopOthers(Slot<R> me) {
        giveExclusive(me);
        for (Slot<R> slot : active) {
            slot.gaveWay |= slot.state == State.AWAITING;
        }
        if (me.countsStops) {
            stopper = me;
            stopStart = threads.nanoTime();
        }
    }

    /** 放棄獨占。中途轉給卡在鎖上的人時，其他人仍然停著，時間算在當初要求的人身上。 */
    private void resumeOthers() {
        giveExclusive(null);
        if (stopper != null) {
            long now = threads.nanoTime();
            stopper.stoppedNanos += now - stopStart;
            stopper.releasedAt = now;
            stopper = null;
        }
    }

    /**
     * 目前的持有者用完了：交給最近一個還需要的出借者，沒有就釋放。
     *
     * <p>已經離開的出借者不可以經過，即使馬上會換人：{@link #enter} 不拿 mutex 就看 {@link #token}，那個人剛好在這時
     * 進來的話，會以為輪到自己而不排隊。
     */
    private void handDown() {
        for (Loan<R> loan; (loan = loans.poll()) != null; ) {
            // 關閉伺服器時可能中途失去獨占，這時其他人已經在執行，不能再還給出借者
            boolean withExclusive = loan.withExclusive && exclusive != null;
            if (!withExclusive) {
                resumeOthers();
            }
            // 出借者離開了，但它自己的權利也是轉來的，而且要保留到工作單位結束
            if (!loan.fromDone || !loans.isEmpty() && !loans.peek().toDone) {
                if (withExclusive) {
                    giveExclusive(loan.from);
                }
                token = loan.from;
                return;
            }
        }
        resumeOthers();
        token = null;
        releases++;
    }

    /** 有上限的等待已經失敗過一次，而且權杖還在同一次持有裡。 */
    private boolean stillMissed(Slot<R> me, long limitNanos) {
        return limitNanos != 0L && me.missedAt == releases && me.state == State.RUNNING && token != null && token != me;
    }

    /** 等待結束後呼叫；拿到了，或關閉伺服器時放棄的也一樣，不影響下一次持有。 */
    private void rememberMiss(Slot<R> me) {
        me.missedAt = token == me ? -1L : releases;
    }

    /** 權杖的持有者卡在我的鎖上，或停下來等別人：先轉過來，做完再還。 */
    private void takeOver(Slot<R> me) {
        Slot<R> holder = token;
        if (holder.state == State.AWAITING) {
            // 已經放掉獨占了，見 lends
            loans.push(new Loan<>(holder, me, false, true));
            noteGivenAway(holder);
            holder.gaveToken = true;
            token = me;
            return;
        }
        loans.push(new Loan<>(holder, me, exclusive == holder, false));
        if (holder.blame != null) {
            holder.blame.lockHandoffs.increment();
        }
        if (me.touched && holder.abroad) {
            reportHalfDone(me, holder);
        }
        holder.state = State.YIELDED;
        overtake(holder);
        if (exclusive == holder) {
            giveExclusive(me);
        }
        token = me;
    }

    /** 停下來等別人的 {@code holder} 第一次失去原本的權利。同一次等待只記一次，等很久時才不會一直累積。 */
    private void noteGivenAway(Slot<R> holder) {
        holder.gaveWay = true;
        if (!holder.gaveToken && !holder.gaveExclusive) {
            overtake(holder);
        }
    }

    /** {@code slot} 停下來等別人已經夠久，{@code me} 也等得夠久，可以先走。等待很快就結束時誰都不插隊。 */
    private boolean givesWay(Slot<R> slot, Slot<R> me) {
        if (slot.state != State.AWAITING) {
            return false;
        }
        if (slot.gaveWay) {
            return true;
        }
        long now = threads.nanoTime();
        return now - slot.awaitSince >= slot.awaitPatience && now - me.waitStart >= slot.awaitPatience;
    }

    /** 權杖的持有者 {@code holder} 停下來等別人，可以先轉走。還有獨占時不行，要由它自己先放。 */
    private boolean lends(Slot<R> holder, Slot<R> me, boolean waiting) {
        return holder != null && holder != me && exclusive == null && (waiting ? givesWay(holder, me) : holder.state == State.AWAITING && holder.gaveWay);
    }

    /** 持有獨占的人停下來等別人時，請它放掉。它不在協調器裡等，所以要另外叫醒。 */
    private void askForExclusive(Slot<R> me) {
        Slot<R> holder = exclusive;
        if (holder != null && holder != me && !holder.asked && givesWay(holder, me) && !kept(me) && !borrowsExclusive()) {
            holder.asked = true;
            wakeups.add(holder.thread);
        }
    }

    /**
     * 目前的獨占是從卡在鎖上的人手中借來的，而他還沒用完。他可能在別的區域做到一半，醒來時還要用，所以借到的人停下來等時也不可以放掉。
     */
    boolean borrowsExclusive() {
        for (Loan<R> loan : loans) {
            if (loan.withExclusive && !loan.fromDone) {
                return true;
            }
        }
        return false;
    }

    /** 醒來後要不要等到權杖：原本就有，或區域被存取過，對象可能已經在別的區域。 */
    private boolean needsToken(Slot<R> me) {
        return me.gaveToken || me.gaveExclusive || me.touched;
    }

    /** 出借者存取過我的區域，而且可能改到一半才卡在我的鎖上；不讓我先走就會卡死，只能記錄下來。 */
    private void reportHalfDone(Slot<R> me, Slot<R> holder) {
        if (holder.blame != null) {
            holder.blame.halfDone.increment();
        }
        halfDone.report(holder, " 可能正在 ", me, " 的區域改到一半，卻卡在 ", me, " 手上的鎖（", holder.thread, "），只好讓 ", me,
            " 先往下走；要在觸發事件之前先取得權杖再上鎖");
    }

    /** 給測試核對用。 */
    long wakeNanos() {
        mutex.lock();
        try {
            return wakeNanos;
        } finally {
            mutex.unlock();
        }
    }

    /** 給測試核對用：現在呼叫 {@link #touchForeign} 會不會直接同意，也沒有事要告知。 */
    boolean isSettled(R target) {
        Slot<R> me = slots.get();
        return isDeclared(me, target) && (me.call == null ? me.unit : me.call).seenByTouch == me.overtakes;
    }

    /** 給測試核對用：目前的獨占是我因為鎖而借來的，停下來等也不會放掉。 */
    boolean holdsBorrowedExclusive() {
        mutex.lock();
        try {
            return exclusive == slots.get() && borrowsExclusive();
        } finally {
            unlock();
        }
    }

    /** 給測試核對用。 */
    Thread exclusiveThread() {
        Slot<R> holder = exclusive;
        return holder == null ? null : holder.thread;
    }

    private CrossRegionConflictException conflict(Slot<R> me, R target, String reason) {
        me.blame.conflicts.increment();
        return new CrossRegionConflictException(me.blame.plugin,
            "外掛 " + me.blame.plugin + " 無法存取 " + name(target) + "：" + reason);
    }

    /**
     * 把權利借出來、自己卻在別的區域做到一半的執行緒。不能只比對它碰過哪些區域：這段期間區域可能合併，
     * 識別物件會換掉。所以這時借到權利的人只能碰自己的區域。
     */
    private Slot<R> lenderAbroad(Slot<R> me) {
        for (Slot<R> slot : active) {
            if (slot != me && slot.abroad && !slot.open()) {
                return slot;
            }
        }
        return null;
    }

    /** 正在執行該區域，而且停在不能讓別人存取的地方。停在通知外掛之前，或外掛自己停下來等別人的不算。 */
    private Slot<R> operating(R target, Slot<R> me) {
        for (Slot<R> slot : active) {
            if (slot != me && target != null && (slot.region == target && slot.state.midOperation() && !slot.open() || slot.halfway.contains(target))) {
                return slot;
            }
        }
        return null;
    }

    /** 有人暫時放開大家，但核心可能正在這個區域做到一半：他存取過這裡，或他停下來等別人時說過。 */
    private boolean kept(Slot<R> slot) {
        if (letting == null && holding == 0 || slot.region == null) {
            return false;
        }
        if (letting != null && letting != slot && letting.visited.contains(slot.region)) {
            return true;
        }
        if (holding != 0) {
            for (Slot<R> other : active) {
                if (other != slot && other.halfway.contains(slot.region)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 停著我的區域的人已經等完，在做剩下的步驟時卡在我手上的鎖：不讓我先走就會卡死。他自己沒有在動，不會同時存取。 */
    private Slot<R> keeperNeedsMyLock(Slot<R> me) {
        for (Slot<R> slot : active) {
            if (slot != me && slot.halfway.contains(me.region) && stuck(slot, me, false, false)) {
                return slot;
            }
        }
        return null;
    }

    private void markTouched(R target) {
        for (Slot<R> slot : active) {
            slot.touched |= target != null && slot.region == target && slot.open();
        }
    }

    /** 工作單位開始之前能不能直接拿權杖；有人在等所有人停住時要讓他先。 */
    private boolean tokenFree() {
        if (token != null) {
            return false;
        }
        return !reserving();
    }

    private boolean reserving() {
        for (Slot<R> slot : active) {
            if (slot.state == State.RESERVING && !kept(slot)) {
                return true;
            }
        }
        return false;
    }

    /** 重算 busy，把等到條件的執行緒改回執行中，並喚醒可以自己往前走的人。每次改變權利或狀態後都要呼叫。 */
    private void settle() {
        boolean stop = exclusive != null;
        boolean hung = false;
        for (Slot<R> slot : active) {
            stop |= slot.state == State.RESERVING && letting == null && !kept(slot) || slot.state == State.BORROWING;
            hung |= slot.hung;
        }
        // 被當成卡死的執行緒要走一次完整的安全點，才會知道它又有進展
        busy = stop || hung || !loans.isEmpty() || letting != null || holding != 0;
        keeper = token != null && token.used && exclusive == null ? token : null;
        Slot<R> first = null;
        boolean spinning = false;
        int waiting = 0;
        for (Slot<R> slot : active) {
            // 由歸還的人直接改回執行中，否則連續的獨占要求會讓它一直醒來又得再等
            boolean go = switch (slot.state) {
                case CLEAN -> !stop && !kept(slot);
                case HELD -> (exclusive == null || exclusive == slot) && !kept(slot);
                case QUEUED, CLAIMING -> token == slot && !kept(slot);
                case YIELDED -> token == slot;
                case RETURNING -> (needsToken(slot) ? token == slot : exclusive == null || exclusive == slot) && !kept(slot);
                default -> false;
            };
            if (go) {
                slot.state = State.RUNNING;
                signal(slot);
            } else if ((slot.state == State.QUEUED || slot.state == State.CLAIMING && !stop || slot.state == State.RETURNING && needsToken(slot)) && !kept(slot)) {
                // 等在工作單位之前的人空轉時不看權杖，只能靠喚醒
                spinning |= slot.state == State.QUEUED && !slot.parked;
                waiting++;
                if (first == null || slot.waitStart - first.waitStart < 0) {
                    first = slot;
                }
            }
        }
        if (token != null) {
            if (token.state == State.BORROWING && othersStopped(token, false)) {
                signal(token);
            } else if (token.state == State.AWAITING && token.gaveWay && exclusive == null) {
                signalNext(first, stop); // 權杖回到停下來等別人的人手上，他還用不到
            }
        } else if (first != null) {
            if (threads.nanoTime() - first.waitStart > config.patience(waiting, wakeNanos)) {
                token = first;
                first.state = State.RUNNING;
                signal(first);
            } else if (!spinning) {
                signal(first);
            }
        } else if (stop) {
            signalNext(null, true);
        }
    }

    private void signalNext(Slot<R> first, boolean stop) {
        if (first != null) {
            signal(first);
        } else if (stop) {
            for (Slot<R> slot : active) {
                if (slot.state == State.RESERVING && !kept(slot) && othersStopped(slot, false)) {
                    signal(slot);
                    break;
                }
            }
        }
    }

    private void signal(Slot<R> slot) {
        slot.signal = true; // 一定要先改再看 parked，見 pause
        if (slot.parked && slot.wokenAt == 0) { // 已經叫過就不必再叫
            slot.wokenAt = threads.nanoTime();
            wakeups.add(slot.thread);
        }
    }

    /** 換成等待狀態直到可以繼續，回傳是否真的等過。{@code probe} 表示不必先等一段時間，立刻查鎖。 */
    private boolean await(Slot<R> me, State state, boolean probe) {
        try {
            return awaitTurn(me, state, probe);
        } catch (Throwable e) {
            // 堆疊或記憶體不夠。狀態停在等待中的話，別人會以為這條執行緒已經停住，權利傳到這裡也傳不下去
            me.state = State.RUNNING;
            settle();
            throw e;
        }
    }

    private boolean awaitTurn(Slot<R> me, State state, boolean probe) {
        long start = threads.nanoTime();
        chargeRun(me, start);
        me.state = state;
        me.waitStart = start;
        settle();
        boolean waited = me.state != State.RUNNING;
        long nextProbe = probe ? start : start + config.probeNanos();
        long nextReport = start + config.reportNanos();
        boolean interrupted = false;
        boolean paused = false;
        long now = start;
        boolean carryingLock = false;
        while (me.state != State.RUNNING) {
            askForExclusive(me);
            if (advance(me, now - nextProbe >= 0)) {
                // 照順序輪到時沒有轉移紀錄；有的話，權利是從卡在我的鎖上的人手中轉來的
                carryingLock = me.region != null
                    && (state == State.CLEAN || (state == State.RESERVING || state == State.CLAIMING) && !loans.isEmpty() && !loans.peek().awaiting);
                break;
            }
            if (closed && giveUp(me, start, now)) {
                me.state = State.RUNNING;
                waited = paused; // 沒有放開過 mutex，誰都沒有機會前進。說成等待過的話，呼叫者會一直重做
                break;
            }
            // 別人持有獨占時不可以放棄：它可能正在存取我的區域
            boolean forToken = (me.state == State.QUEUED || me.state == State.CLAIMING || me.state == State.RETURNING && !me.gaveExclusive) && !me.touched;
            long patience = forToken ? me.tokenLimit : me.state == State.BORROWING && me.call == null ? me.limit : 0L;
            if (patience != 0L && now - start >= patience && exclusive == null && !kept(me)) {
                me.state = State.RUNNING;
                break;
            }
            if (me.patience != null && (me.state == State.RESERVING || me.state == State.BORROWING) && exclusive == null
                && !kept(me) && isOver(me, now - start)) {
                me.state = State.RUNNING;
                break;
            }
            if (now - nextProbe >= 0) {
                nextProbe = now + config.probeNanos();
            }
            reportLongBorrow(now);
            if (now - nextReport >= 0) {
                nextReport = now + config.reportNanos();
                report(me, " 已等待 ", (now - start) / 1_000_000, " ms");
            }
            pause(me, now, nextProbe - now);
            paused = true;
            interrupted |= Thread.interrupted();
            now = threads.nanoTime();
        }
        if (state == State.BORROWING && me.limit != 0L && me.call == null) {
            me.limit = Math.max(1L, me.limit - (now - start)); // 每次重算的話，外掛接住例外再試就會一直停下去
        }
        progress(me);
        settle();
        if (carryingLock) {
            Slot<R> waiting = token == me ? loans.peek().from : token;
            carriedLock.report(me, " 帶著鎖停在工作單位之間，", waiting, " 正在等那把鎖，只好讓它先往下走；", waiting, " 可能正在它的區域做到一半");
        }
        me.callStart = now;
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return waited;
    }

    private boolean isOver(Slot<R> me, long waited) {
        List<Running<R>> running = new ArrayList<>();
        for (Slot<R> slot : active) {
            if (slot != me && slot.state == State.RUNNING) {
                running.add(new Running<>(slot.thread, slot.region));
            }
        }
        try {
            return me.patience.isOver(waited, running);
        } catch (Throwable e) {
            return true; // 丟出去的話會留在名單上，權利再也傳不下去
        }
    }

    /** 只能由等待的人發現：停住別人的執行緒可能一直不會回到這裡。 */
    private void reportLongBorrow(long now) {
        Slot<R> holder = exclusive;
        if (holder == null || !holder.abroad || holder.limit == 0L || holder.call != null || holder.reportedLong
            || now - holder.abroadSince < LONG_BORROW_NANOS) {
            return;
        }
        holder.reportedLong = true;
        longBorrow.report("外掛 ", holder.blame.plugin, " 存取別的區域之後，已經停住其他區域 ", (now - holder.abroadSince) / 1_000_000, " ms（",
            holder, "）。它可能正在等別的區域做完某件事，而那個區域正停著等它；把 config/lightcone.yml 的 plugins.borrow-regions 設為 false 可以避免，"
            + "但它存取別的區域時會丟出例外");
    }

    /**
     * 關閉伺服器後是否放棄等待。每次等待最多持續一段寬限時間；已經讓人等到逾時的執行緒，在它有進展之前不再等第二次，
     * 否則卡死的外掛會讓關閉伺服器的時間隨著呼叫次數一直累加。
     */
    private boolean giveUp(Slot<R> me, long start, long now) {
        boolean expired = now - (start - closedAt > 0 ? start : closedAt) >= config.closeGraceNanos();
        boolean needsEveryone = me.state == State.RESERVING || me.state == State.BORROWING;
        boolean hopeless = false;
        for (Slot<R> slot : active) {
            if (slot != me && slot.state == State.RUNNING && (slot == token || needsEveryone)) {
                slot.hung |= expired && now - slot.progressAt >= config.closeGraceNanos();
                hopeless |= slot.hung;
            }
        }
        return expired || hopeless;
    }

    private void progress(Slot<R> me) {
        if (closed) {
            me.progressAt = threads.nanoTime();
            me.hung = false;
        }
    }

    /** 試著自己往前走。查鎖很貴，只有 {@code probe} 為真時才查。 */
    private boolean advance(Slot<R> me, boolean probe) {
        if (kept(me)) {
            Slot<R> keeper = probe ? keeperNeedsMyLock(me) : null;
            if (keeper == null) {
                return false; // 就算別人在等我手上的鎖也一樣：往下走的話，會和做到一半的核心同時存取我的區域
            }
            if (me.state == State.CLEAN || me.state == State.HELD) {
                overtake(keeper);
                me.state = exclusive == null ? State.RUNNING : State.HELD;
                return true;
            }
        }
        switch (me.state) {
            case QUEUED, CLAIMING -> {
                if (me.state == State.QUEUED ? token == null : tokenFree()) {
                    token = me;
                } else if ((me.state == State.QUEUED || !reserving()) && lends(token, me, true) || probe && holderNeedsMyLock(me)) {
                    takeOver(me);
                } else {
                    return false;
                }
            }
            case RETURNING -> {
                if (!needsToken(me)) {
                    if (exclusive != null) {
                        return passHolder(me, probe); // 別人可能正在存取我的區域
                    }
                } else if (token == null) {
                    token = me;
                } else if (lends(token, me, true) || probe && holderNeedsMyLock(me)) {
                    takeOver(me);
                } else {
                    return false;
                }
            }
            case RESERVING -> {
                if ((token == null || lends(token, me, true)) && othersStopped(me, probe)) {
                    if (token == null) {
                        token = me;
                    } else {
                        takeOver(me);
                    }
                    stopOthers(me);
                    me.used = true;
                } else if (probe && holderNeedsMyLock(me)) {
                    takeOver(me);
                } else {
                    return false;
                }
            }
            case BORROWING -> {
                if (!othersStopped(me, probe)) {
                    return false;
                }
                stopOthers(me);
            }
            case YIELDED -> {
                if (!lends(token, me, true) && (!probe || !holderNeedsMyLock(me))) {
                    return false;
                }
                takeOver(me);
            }
            default -> { // CLEAN、HELD：對方要等我放掉鎖，只能先往下走
                return passHolder(me, probe);
            }
        }
        me.state = State.RUNNING;
        return true;
    }

    /** 不需要權利，只是要先往下走，讓持有者拿得到鎖。 */
    private boolean passHolder(Slot<R> me, boolean probe) {
        if (!probe || !holderNeedsMyLock(me)) {
            return false;
        }
        overtake(token);
        if (token.blame != null) {
            token.blame.lockPasses.increment();
        }
        me.state = exclusive == null ? State.RUNNING : State.HELD;
        return true;
    }

    /** 預先要求獨占時，停在操作中途的不算停住：權杖空著，它們會自己做完。停下來等別人的例外，它等的人可能就停在這裡。 */
    private boolean othersStopped(Slot<R> me, boolean probe) {
        boolean clean = me.state == State.RESERVING;
        for (Slot<R> slot : active) {
            if (slot == me || stopped(slot, me, clean)) {
                continue;
            }
            if (!probe || slot.state != State.RUNNING || !stuck(slot, me, true, clean)) {
                return false;
            }
        }
        return true;
    }

    private boolean stopped(Slot<R> slot, Slot<R> me, boolean clean) {
        if (slot.state == State.AWAITING) {
            return givesWay(slot, me);
        }
        if (clean && slot.state != State.RUNNING && kept(slot)) {
            return true; // 輪不到它，等它做完的話要等到別人不再停著它
        }
        if (clean && slot.state == State.YIELDED) {
            // 借走權杖的人停下來等別人，還不了，所以它也做不完
            return token != null && token != me && givesWay(token, me);
        }
        return slot.state != State.RUNNING && !(clean && slot.state.midOperation());
    }

    private boolean holderNeedsMyLock(Slot<R> me) {
        // 停下來等別人的人要自己先放掉獨占，見 askForExclusive
        return token != null && token != me && !(token.state == State.AWAITING && exclusive == token) && stuck(token, me, false, false);
    }

    /**
     * 鎖的擁有者不會動：是 {@code me} 自己；{@code others} 為真時，已經停住的人也算。
     *
     * <p>擁有者拿著鎖停下來等別人時一律算。查不到他在等誰，可能就是 {@code me} 要做的事，不讓 {@code me} 先走就會互相等。
     */
    private boolean motionless(long id, Slot<R> me, boolean others, boolean clean) {
        if (id == me.thread.threadId()) {
            return true;
        }
        for (Slot<R> owner : active) {
            if (owner.thread.threadId() == id) {
                // 區域被停著的人要等別人等完才會動，那個人等的可能就是我
                return others ? stopped(owner, me, clean) : givesWay(owner, me) || owner.state != State.RUNNING && kept(owner);
            }
        }
        return false;
    }

    /** 是否直接或間接在等某把鎖，而鎖的擁有者不會動，見 {@link #motionless}。 */
    private boolean stuck(Slot<R> slot, Slot<R> me, boolean others, boolean clean) {
        List<Long> chain = new ArrayList<>();
        long id = slot.thread.threadId();
        do {
            if (chain.contains(id)) {
                return false;
            }
            chain.add(id);
            id = threads.lockOwner(id);
            if (id == ThreadControl.NO_OWNER) {
                return false;
            }
        } while (!motionless(id, me, others, clean));
        // 查前一段時後一段可能還在動，確定尾端不動之後要往回再查一次
        for (int i = chain.size() - 2; i >= 0; i--) {
            if (threads.lockOwner(chain.get(i)) != chain.get(i + 1)) {
                return false;
            }
        }
        return true;
    }

    /** 放掉 mutex 等到有進展或時間到，回來時重新持有。 */
    private void pause(Slot<R> me, long now, long nanos) {
        GateStats blame = me.state == State.YIELDED ? null : blamed(me);
        Awake awake = new Awake(me, me.state == State.QUEUED);
        me.signal = false;
        unlock();
        long awakeAt;
        try {
            if (!threads.spin(awake, Math.min(nanos, config.spinNanos()))) {
                me.parked = true;
                // 先公布 parked 再看一次條件：歸還的人是先改條件再看 parked，兩邊不會同時錯過
                if (!awake.getAsBoolean()) {
                    threads.park(nanos);
                }
            }
            awakeAt = threads.nanoTime();
            if (blame != null) {
                blame.blockedNanos.add(awakeAt - now);
            }
        } finally {
            if (me.parked) {
                me.parked = false;
            }
            mutex.lock(); // 出錯時呼叫者也會放開它
        }
        if (me.wokenAt != 0) {
            long took = Math.clamp(awakeAt - me.wokenAt, 0L, MAX_WAKE_NANOS);
            me.wokenAt = 0;
            wakeNanos += (took - wakeNanos) / 8;
        }
    }

    /** 目前是誰讓 {@code me} 等。 */
    private GateStats blamed(Slot<R> me) {
        if (token != null) {
            return token == me ? null : token.stop != null ? token.stop : token.blame;
        }
        for (Slot<R> slot : active) {
            if (slot != me && slot.state == State.RESERVING) {
                return slot.blame;
            }
        }
        return null;
    }

    /**
     * 收集狀態後交給另一條執行緒輸出：接收者可能又呼叫這個類別，用等待中的執行緒輸出會蓋掉它的等待狀態；
     * 也不能等離開等待才輸出，真的卡死的等待永遠不會離開。同時最多一份，上一份還沒輸出完就放棄並回傳 false。
     *
     * @param reason 依序接起來；執行緒會換成它正在等的鎖。不可以由呼叫者先接好：第一次接字串要多用好幾 KB 的堆疊，可能在那裡失敗
     */
    private boolean report(Object... reason) {
        if (reporting != null && reporting.isAlive()) {
            return false;
        }
        try {
            StringBuilder builder = new StringBuilder();
            for (Object part : reason) {
                builder.append(part instanceof Thread waiting ? threads.lockName(waiting.threadId()) : part);
            }
            builder.append('\n');
            try {
                builder.append(describeAll());
            } catch (Throwable e) {
                builder.append("無法輸出狀態：").append(e.getClass().getName());
            }
            String text = builder.toString();
            // 繼承 ThreadLocal 會執行外掛的程式碼，而這裡還拿著 mutex
            reporting = Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false).name("LightCone 外掛診斷").unstarted(() -> {
                try {
                    reporter.accept(text);
                } catch (Throwable ignored) {
                    // 沒有別的地方可以回報
                }
            });
            reporting.start();
            return true;
        } catch (Throwable e) {
            // 診斷失敗不可以影響等待中的操作，否則等待者會留在名單上，權利再也傳不下去
            return false;
        }
    }

    // ───── 統計與診斷 ─────

    private void chargeRun(Slot<R> me, long now) {
        if (me.call != null) {
            long elapsed = now - me.callStart;
            if (elapsed <= 0L) {
                return; // 這一刻已經算過，或讀了時間之後又等待過
            }
            me.call.payer.runNanos += elapsed;
        }
        me.callStart = now;
    }

    /** 依外掛名稱排序的統計快照。 */
    public Map<String, GateStats.Snapshot> stats() {
        Map<String, GateStats.Snapshot> result = new TreeMap<>();
        stats.forEach((plugin, entry) -> result.put(plugin, entry.snapshot()));
        return result;
    }

    /** 沒有呼叫過時是 null。 */
    GateStats.Snapshot stats(String plugin) {
        GateStats entry = stats.get(plugin);
        return entry == null ? null : entry.snapshot();
    }

    /** 目前狀態與相關執行緒的堆疊，給逾時診斷用。 */
    public String dump() {
        mutex.lock();
        try {
            return describeAll();
        } finally {
            unlock();
        }
    }

    private String describeAll() {
        StringBuilder text = new StringBuilder("權杖：").append(token).append("，獨占：").append(exclusive)
            .append(closed ? "，已關閉\n" : "\n");
        for (Loan<R> loan : loans) {
            text.append("因為鎖而轉走：").append(loan.from).append(" → ").append(loan.to).append('\n');
        }
        for (Slot<R> slot : active) {
            text.append(describe(slot)).append('\n');
            StackTraceElement[] stack = slot.thread.getStackTrace();
            for (int i = 0; i < Math.min(stack.length, 20); i++) {
                text.append("    at ").append(stack[i]).append('\n');
            }
        }
        return text.toString();
    }

    /** 區域可能正在被別人修改，toString 失敗時改用類別名稱。 */
    private static String name(Object region) {
        try {
            return String.valueOf(region);
        } catch (Throwable e) {
            return region.getClass().getName() + "（" + e.getClass().getSimpleName() + "）";
        }
    }

    private String describe(Slot<R> slot) {
        long owner = threads.lockOwner(slot.thread.threadId());
        Call call = slot.call;
        return slot + "［" + slot.state + "，區域 " + name(slot.region)
            + (call == null ? "" : "，外掛 " + call.stats.plugin)
            + (slot.cause == null ? "" : "，原因 " + slot.cause.getClass().getName())
            + (slot.used ? "，權利保留到工作單位結束" : "")
            + (slot.touched ? "，區域被別人存取過" : "")
            + (owner == ThreadControl.NO_OWNER ? "" : "，等待執行緒 #" + owner + " 的鎖 " + threads.lockName(slot.thread.threadId()))
            + (slot.thread.isAlive() ? "］" : "，執行緒已結束］");
    }
}
