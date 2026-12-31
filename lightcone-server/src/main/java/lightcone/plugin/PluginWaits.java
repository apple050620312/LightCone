package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import io.papermc.paper.plugin.configuration.PluginMeta;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lightcone.config.LightConeConfig;
import lightcone.region.NotOwnedException;
import lightcone.world.WorldUnloadedException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * 標示支援區域執行緒的外掛停下來等別人做完一件事。載入它們的類別時，{@link WaitCalls} 把 {@code CompletableFuture.join} 這類呼叫換成
 * 這裡的方法。
 *
 * <p>它在區域執行緒上等的，常常是別的區域的工作。那個區域可能正停著等它手上的權杖，或因為排隊的外掛要停住所有區域而停著，這時誰都
 * 不能前進。所以等得夠久、又有人在等時，把這條執行緒當成停住，手上的權利先給別人，見 {@link PluginGate#beginWait}。
 *
 * <p>先用原本的方法等一小段時間，多數等待到這裡就結束，和沒有改寫時相同。之後只反覆查看做完了沒有，不呼叫原本的方法：
 * {@code CompletableFuture} 會讓等待的執行緒幫忙執行後續的動作，而那是外掛的程式碼，要等別人歸還之後才可以執行。結果與例外最後都由
 * 原本的方法產生。
 *
 * <p>例外：這個工作單位先前存取過的區域因為核心可能做到一半而停著時，沒有期限的等待到 {@link StopPatience#LIMIT_NANOS} 為止，之後丟出
 * {@link NotOwnedException}，和拿不到別的區域時相同。有期限的照外掛自己的期限。
 */
public final class PluginWaits {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();
    /** 只有測試會改。 */
    static Supplier<StopPatience> newPatience = StopPatience::toResume;
    /**
     * 停著先前存取過的區域時，沒有期限的等待最多等這麼久：等的可能正是那些區域的工作，那就永遠等不到。只有測試會改。
     */
    static long endlessNanos = StopPatience.LIMIT_NANOS;

    /** 等這麼久之後才讓別人先走。 */
    static final long PATIENCE_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    /** 同一個工作單位裡已經讓過之後改用這個：連續等很多件事的時候，不必每一件都從頭等起。 */
    static final long NEXT_PATIENCE_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);
    /** 兩次等待相隔不到這麼久，就當成同一次：有些外掛自己寫迴圈，每次只等一下。 */
    private static final long SAME_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);
    /** 不論如何都先用原本的方法等這麼久，讓它有機會幫忙執行工作。 */
    private static final long FIRST_NANOS = TimeUnit.MICROSECONDS.toNanos(200L);
    private static final long MIN_PAUSE_NANOS = TimeUnit.MICROSECONDS.toNanos(50L);
    private static final long MAX_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);

    /** 查看做完了沒有、以及限時等待，都用 JDK 或伺服器自己的寫法。外掛自己實作的可能要呼叫 {@code get} 才開始做。 */
    private static final ClassValue<Boolean> PLAIN = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                return isPlain(type.getMethod("isDone").getDeclaringClass()) && isPlain(type.getMethod("get").getDeclaringClass())
                    && isPlain(type.getMethod("get", long.class, TimeUnit.class).getDeclaringClass())
                    && (!CompletableFuture.class.isAssignableFrom(type) || isPlain(type.getMethod("join").getDeclaringClass()));
            } catch (final NoSuchMethodException | LinkageError e) {
                return false;
            }
        }

        private static boolean isPlain(final Class<?> declaring) {
            final ClassLoader loader = declaring.getClassLoader();
            return loader == null || loader == ClassLoader.getPlatformClassLoader() || loader == PluginWaits.class.getClassLoader();
        }
    };

    /** 建立 {@link #newPatience} 失敗時改用這個。 */
    private static final PluginGate.Patience<Object> SIMPLE_PATIENCE = (waited, running) -> waited > StopPatience.LIMIT_NANOS;

    private static final StackWalker STACK = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String ENTITY_SCHEDULER = "io.papermc.paper.threadedregions.EntityScheduler";
    private static final String SCHEDULERS = "io.papermc.paper.threadedregions.scheduler.";

    private PluginWaits() {}

    /** 沒有排隊的外掛時不會互相等待，完全不必改寫。 */
    static boolean isUsed() {
        return PluginTiers.hasQueued() && LightConeConfig.get().plugins.yieldWhileWaiting();
    }

    // ───── 由改寫後的外掛呼叫，每一種宣告的型別各一個：方法參照的第一個參數要和原本完全相同 ─────

    public static Object join(final CompletableFuture<?> future) {
        final PluginContext context = future.isDone() ? null : waiting();
        if (context != null && PLAIN.get(future.getClass())) {
            await(context, future, null, Long.MAX_VALUE, false);
        }
        return future.join();
    }

    public static Object get(final Future<?> future) throws InterruptedException, ExecutionException {
        final PluginContext context = future.isDone() ? null : waiting();
        if (context != null && PLAIN.get(future.getClass())) {
            await(context, future, null, Long.MAX_VALUE, true);
        }
        return future.get();
    }

    public static Object get(final CompletableFuture<?> future) throws InterruptedException, ExecutionException {
        return get((Future<?>)future);
    }

    public static Object get(final FutureTask<?> future) throws InterruptedException, ExecutionException {
        return get((Future<?>)future);
    }

    public static Object get(final RunnableFuture<?> future) throws InterruptedException, ExecutionException {
        return get((Future<?>)future);
    }

    public static Object get(final ScheduledFuture<?> future) throws InterruptedException, ExecutionException {
        return get((Future<?>)future);
    }

    public static Object get(final RunnableScheduledFuture<?> future) throws InterruptedException, ExecutionException {
        return get((Future<?>)future);
    }

    public static Object get(final Future<?> future, final long time, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        final PluginContext context = future.isDone() || unit == null ? null : waiting();
        if (context == null || !PLAIN.get(future.getClass())) {
            return future.get(time, unit);
        }
        final long limit = unit.toNanos(time);
        final long start = System.nanoTime();
        await(context, future, null, limit, true);
        return future.get(Math.max(0L, limit - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
    }

    public static Object get(final CompletableFuture<?> future, final long time, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        return get((Future<?>)future, time, unit);
    }

    public static Object get(final FutureTask<?> future, final long time, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        return get((Future<?>)future, time, unit);
    }

    public static Object get(final RunnableFuture<?> future, final long time, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        return get((Future<?>)future, time, unit);
    }

    public static Object get(final ScheduledFuture<?> future, final long time, final TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
        return get((Future<?>)future, time, unit);
    }

    public static Object get(final RunnableScheduledFuture<?> future, final long time, final TimeUnit unit)
        throws InterruptedException, ExecutionException, TimeoutException {
        return get((Future<?>)future, time, unit);
    }

    public static void await(final CountDownLatch latch) throws InterruptedException {
        final PluginContext context = latch.getCount() == 0L ? null : waiting();
        if (context != null) {
            await(context, null, latch, Long.MAX_VALUE, true);
        }
        latch.await();
    }

    public static boolean await(final CountDownLatch latch, final long time, final TimeUnit unit) throws InterruptedException {
        final PluginContext context = latch.getCount() == 0L || unit == null ? null : waiting();
        if (context == null) {
            return latch.await(time, unit);
        }
        final long limit = unit.toNanos(time);
        final long start = System.nanoTime();
        await(context, null, latch, limit, true);
        return latch.await(Math.max(0L, limit - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
    }

    public static void park() {
        final PluginContext context = waiting();
        if (context == null || !park(context, null, Long.MAX_VALUE)) {
            LockSupport.park();
        }
    }

    public static void park(final Object blocker) {
        final PluginContext context = waiting();
        if (context == null || !park(context, blocker, Long.MAX_VALUE)) {
            LockSupport.park(blocker);
        }
    }

    public static void parkNanos(final long nanos) {
        final PluginContext context = nanos > 0L ? waiting() : null;
        if (context == null || !park(context, null, nanos)) {
            LockSupport.parkNanos(nanos);
        }
    }

    public static void parkNanos(final Object blocker, final long nanos) {
        final PluginContext context = nanos > 0L ? waiting() : null;
        if (context == null || !park(context, blocker, nanos)) {
            LockSupport.parkNanos(blocker, nanos);
        }
    }

    public static void parkUntil(final long deadline) {
        parkUntil(null, deadline);
    }

    public static void parkUntil(final Object blocker, final long deadline) {
        final long left = deadline - System.currentTimeMillis();
        final PluginContext context = left > 0L ? waiting() : null;
        if (context == null || !park(context, blocker, TimeUnit.MILLISECONDS.toNanos(left))) {
            LockSupport.parkUntil(blocker, deadline);
        }
    }

    // ───── 等待 ─────

    /** 可以讓別人先走時才不是 {@code null}。堆疊上有排隊的外掛時不行：在 Paper 上，它停下來時整個主執行緒也停著。 */
    private static @Nullable PluginContext waiting() {
        if (!PluginTiers.hasQueued() || !(Thread.currentThread() instanceof final TickThread thread)) {
            return null;
        }
        final PluginContext context = thread.lightcone$plugins;
        return context.inUnit && !context.runsQueuedCode() && context.areaLocks == 0 ? context : null;
    }

    private static boolean isDone(final @Nullable Future<?> future, final @Nullable CountDownLatch latch) {
        return latch == null ? future.isDone() : latch.getCount() == 0L;
    }

    /** 等到做完、時間用完，或在 {@code interruptible} 時被中斷。中斷旗標一律留著，由原本的方法處理。 */
    private static void await(final PluginContext context, final @Nullable Future<?> future, final @Nullable CountDownLatch latch, final long limit,
                              final boolean interruptible) {
        final long start = System.nanoTime();
        final long since = since(context, start);
        final long patience = patience(context);
        final long first = Math.min(limit, Math.max(FIRST_NANOS, patience - (start - since)));
        boolean interrupted = false;
        try {
            for (long left = first; left > 0L; left = first - (System.nanoTime() - start)) {
                try {
                    if (latch == null) {
                        future.get(left, TimeUnit.NANOSECONDS);
                    } else {
                        latch.await(left, TimeUnit.NANOSECONDS);
                    }
                } catch (final InterruptedException e) {
                    interrupted = true;
                    if (interruptible) {
                        return;
                    }
                } catch (final TimeoutException | ExecutionException | CancellationException e) {
                    // 做完了沒有要看下面；失敗的由原本的方法丟出
                }
                if (isDone(future, latch)) {
                    return;
                }
            }
            if (System.nanoTime() - start >= limit) {
                return;
            }
            StackRoom.ensure(AreaLock.LOAD_LEVELS, ++context.turns); // 結束時要拿回權利，那時不可以失敗
            final int before = PluginCalls.GATE.overtakes();
            final List<Object> halfway = halfway(context);
            if (!PluginCalls.GATE.beginWait(since, patience, context.midway, halfway)) {
                return;
            }
            final boolean endless = limit == Long.MAX_VALUE && !halfway.isEmpty();
            final long end = endless ? endlessNanos : limit;
            try {
                long pause = MIN_PAUSE_NANOS;
                for (long elapsed; !isDone(future, latch) && (elapsed = System.nanoTime() - start) < end; pause = Math.min(MAX_PAUSE_NANOS, pause * 2L)) {
                    if (Thread.interrupted()) {
                        interrupted = true;
                        if (interruptible) {
                            return;
                        }
                    }
                    if (PluginCalls.GATE.isAsked()) {
                        yieldExclusive(context, halfway);
                    }
                    LockSupport.parkNanos(latch == null ? future : latch, Math.min(pause, end - elapsed));
                }
            } finally {
                end(context, before);
            }
            if (endless && !isDone(future, latch)) { // 拿回權利的途中也可能做完
                throw giveUp(halfway, latch == null ? future : latch);
            }
        } finally {
            context.waitEnded = context.parkStarted = System.nanoTime();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 分不出是被叫醒還是時間到，所以不能分成好幾段等，否則會漏掉叫醒。每次都只等一小段就回去：{@code LockSupport} 本來就可能無故醒來，呼叫的
     * 人會自己再查一次。一直睡下去的話，叫醒剛好被協調器的鎖用掉時就醒不來了：搶不到那把鎖時，JDK 也是用同一個方法等。
     *
     * @return 已經等過；{@code false} 時由呼叫者用原本的方法等
     */
    private static boolean park(final PluginContext context, final @Nullable Object blocker, final long nanos) {
        if (Thread.currentThread().isInterrupted()) {
            return false;
        }
        final long start = System.nanoTime();
        StackRoom.ensure(AreaLock.LOAD_LEVELS, ++context.turns);
        final int before = PluginCalls.GATE.overtakes();
        final long since = since(context, start);
        final List<Object> halfway = halfway(context);
        final boolean endless = nanos == Long.MAX_VALUE;
        if (since == start || halfway.isEmpty() || context.parkNotice != context.notices) { // 前面沒有停著別的區域，或在另一次通知裡：隔得再近也不是同一次
            context.parkStarted = start;
            context.parkNotice = context.notices;
        } else if (endless && start - context.parkStarted >= endlessNanos) { // 呼叫的人剛查過一次，還沒等到
            context.waited = false;
            throw giveUp(halfway, blocker);
        }
        if (!PluginCalls.GATE.beginWait(since, patience(context), context.midway, halfway)) {
            return false;
        }
        try {
            LockSupport.parkNanos(blocker, Math.min(nanos, PATIENCE_NANOS));
            if (PluginCalls.GATE.isAsked()) {
                yieldExclusive(context, halfway);
                final long left = nanos - (System.nanoTime() - start);
                if (left > 0L) {
                    LockSupport.parkNanos(blocker, Math.min(left, PATIENCE_NANOS));
                }
            }
        } finally {
            end(context, before);
            context.waitEnded = System.nanoTime();
            if (!endless) {
                context.parkStarted = context.waitEnded; // 只算連續的、沒有期限的
            }
        }
        return true;
    }

    /**
     * 放棄沒有期限的等待。權利已經拿回來，那些區域也一直停著，所以外掛仍然可以存取先前借過的區域，例如把拿走的物品放回去。
     *
     * @param halfway 停著的區域
     * @param target 正在等的東西
     */
    private static NotOwnedException giveUp(final List<Object> halfway, final @Nullable Object target) {
        final PluginMeta caller = PluginTiers.caller();
        final String plugin = caller == null ? "（不明）" : caller.getName();
        return NotOwnedException.report("Gave up an endless wait of " + plugin, "外掛 " + plugin + " 停下來等 "
            + (target == null ? "別的執行緒" : target.getClass().getName()) + waitingAt(new Throwable().getStackTrace()) + "，等了 "
            + TimeUnit.NANOSECONDS.toSeconds(endlessNanos) + " 秒還沒等到，不再等下去。核心正在通知外掛，這個工作單位先前存取過的區域都停著，"
            + "等的如果是它們的工作就永遠等不到：" + halfway.stream().map(StopPatience::name).collect(Collectors.joining("、"))
            + "。請改用 thenAccept 這類回呼，或替等待加上期限");
    }

    /** 外掛呼叫了哪一種等待，以及在哪一行。 */
    private static String waitingAt(final StackTraceElement[] stack) {
        for (int i = 1; i < stack.length; ++i) {
            if (!stack[i].getClassName().equals(PluginWaits.class.getName())) {
                return "（" + stack[i - 1].getMethodName() + "，" + stack[i].getClassName() + " 第 " + stack[i].getLineNumber() + " 行）";
            }
        }
        return "";
    }

    private static long since(final PluginContext context, final long now) {
        if (!context.waited || now - context.waitEnded > SAME_WAIT_NANOS) {
            context.waited = true;
            context.waitStarted = now;
        }
        context.midway = isMidway(); // 隔得再近也要重新看：外掛可能剛等完就呼叫核心，而核心又在途中通知外掛
        return context.waitStarted;
    }

    /** 直接從排程的工作等的時候，核心沒有做到一半，外掛先前存取的區域都已經做完。 */
    private static List<Object> halfway(final PluginContext context) {
        return context.midway ? PluginCalls.halfway(context) : List.of();
    }

    /**
     * 核心有沒有做到一半的操作。只有從排程的工作直接等才確定沒有：事件的前後，核心可能暫時改過箱子裡的數量，或正在移動實體。
     *
     * <p>要走訪堆疊，但接著就要停下來等，花的時間不算什麼。
     */
    private static boolean isMidway() {
        return STACK.walk(frames -> {
            final Iterator<StackWalker.StackFrame> outer = frames
                .filter(frame -> frame.getDeclaringClass().getClassLoader() == PluginWaits.class.getClassLoader() && frame.getDeclaringClass() != PluginWaits.class)
                .iterator();
            boolean scheduled = false;
            while (outer.hasNext()) {
                final StackWalker.StackFrame frame = outer.next();
                final String name = frame.getClassName();
                if (name.startsWith(SCHEDULERS)) {
                    scheduled = true;
                } else {
                    // 實體被移除時也會執行排程的工作，那時移除只做了一半
                    return !scheduled || name.startsWith(ENTITY_SCHEDULER) && !frame.getMethodName().equals("executeTick");
                }
            }
            return true;
        });
    }

    private static long patience(final PluginContext context) {
        return context.gaveWay ? NEXT_PATIENCE_NANOS : PATIENCE_NANOS;
    }

    private static void yieldExclusive(final PluginContext context, final List<Object> halfway) {
        RegionAccess.pauseBorrowed(context, halfway);
        PluginCalls.GATE.yieldExclusive();
    }

    /**
     * 別人沒有前進過的話什麼都不必做；有的話先等他歸還，之後的狀態和開始前取得權杖時等過一樣。
     *
     * @param before 停下來等之前的 {@link PluginGate#overtakes}
     */
    private static void end(final PluginContext context, final int before) {
        if (PluginCalls.GATE.tryEndWait()) {
            RegionAccess.resumeBorrowed(context); // 正要放掉獨占時丟出例外的話，已經解除了一部分
            context.homeClosed |= WorldUnloadedException.isHomeClosed();
            return;
        }
        String plugin = "（不明）";
        StopPatience patience = null;
        Throwable failure = null;
        try {
            final PluginMeta caller = PluginTiers.caller();
            if (caller != null) {
                plugin = caller.getName();
            }
            if (PluginCalls.GATE.gaveExclusive()) {
                patience = newPatience.get(); // 會讀外掛清單，不可以在協調器裡建立
            }
        } catch (final RuntimeException | Error e) {
            failure = e; // 例如記憶體不足。先拿回權利才可以丟出去，不然區域會在別人以為它停著的時候繼續執行
        }
        try {
            PluginCalls.GATE.endWait(plugin, NativeAccess.WAIT_LIMIT_NANOS, failure == null ? patience : SIMPLE_PATIENCE);
        } catch (final RuntimeException | Error e) {
            failure = e;
        }
        resumed(context, plugin, before, patience);
        switch (failure) {
            case final RuntimeException e -> throw e;
            case final Error e -> throw e;
            case null, default -> {}
        }
    }

    private static void resumed(final PluginContext context, final String plugin, final int before, final @Nullable StopPatience patience) {
        final boolean retained = context.retained;
        PluginCalls.waited(context, true);
        context.gaveWay = true;
        if (!PluginCalls.GATE.hasToken()) {
            context.paused.clear();
            if (retained) {
                RegionAccess.release(context); // 只有關閉伺服器時會拿不回來
            }
            context.lent = false;
        } else {
            NativeAccess.resumed(context, plugin, before);
            RegionAccess.resumeBorrowed(context);
        }
        if (patience != null && patience.gaveUp()) {
            NativeAccess.giveUp(context);
            final String reason = patience.describe();
            if (REPORTED.add(plugin)) {
                LOGGER.warn("外掛 {} 停下來等待之前停住了其他區域，等完之後拿不回來：{}。它在這個工作單位裡不能再存取別的區域，會收到例外；"
                    + "如果剛從別的區域拿走東西，可能放不回去。每個外掛只提醒一次", plugin, reason);
            }
        }
        context.homeClosed |= WorldUnloadedException.isHomeClosed();
    }
}
