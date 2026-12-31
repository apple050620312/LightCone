package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.logging.LogUtils;
import io.papermc.paper.plugin.configuration.PluginMeta;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.FoliaRegionScheduler;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lightcone.config.LightConeConfig;
import lightcone.region.NotOwnedException;
import lightcone.world.WorldUnloadedException;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * 標示支援區域執行緒的外掛，在不屬於那個位置的執行緒上存取世界：暫時停住其他區域讓它做完，不丟出例外。
 *
 * <p>只有擁有權檢查已經沒通過、原本就要丟出例外時才會到這裡，所以寫法正確的外掛不受影響。取得後保留到工作單位結束
 * （這個工作、封包或實體處理完），因為外掛接著還會使用剛拿到的對象，而核心無從得知它用完了沒有。
 *
 * <p>這類外掛平常不拿權杖。第一次存取時工作已經做到一半，不可以像平常一樣等權杖：等待的話，別人可以拿走它或核心先前確認過
 * 的東西。所以只短暫等一下，期間仍然算執行中，別人不能存取這個區域；還是拿不到就照原本的方式丟出例外。記下是哪個
 * {@link Entrance} 之後，那一種工作與那個指令在開始之前先取得權杖，監聽者由 {@link ActionHold} 在動作讀取狀態之前取得，生物的
 * 行為由 {@link MobHold} 在牠的 tick 開始之前取得。同一個外掛的其他入口不受影響，一陣子沒有再存取也會忘記。
 *
 * <p>拿到權杖之後才等其他區域停下，這段期間沒有別人可以進來。外掛可能拿著鎖，或讓別的區域等它的結果；協調器查得到一般的鎖，
 * 查不到的只能靠等待上限，超過就丟出例外，而且這個工作單位不再嘗試。
 */
public final class NativeAccess {

    private static final Logger LOGGER = LogUtils.getLogger();
    static final long WAIT_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(1L);
    /** 核心操作做到一半時，每次最多再等別的區域這麼久。這時放棄會弄丟東西，只用來避免和外掛自己的等待永遠卡住。 */
    static final long FINISH_LIMIT_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();
    /** 操作做到一半時，每次執行區域的期間合計最多等權杖這麼久，大約一個 tick。等不到之後會停一陣子，見 {@link MidwayWaits}。 */
    static final long MIDWAY_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    /** 有任何外掛存取過別的區域，之後一直成立。 */
    private static volatile boolean remembered;
    private static final ClassValue<GoalKind> GOAL_KINDS = new ClassValue<>() {
        @Override
        protected GoalKind computeValue(final Class<?> type) {
            return new GoalKind();
        }
    };
    /** 有任何外掛用過。為 false 時其他入口都直接結束。 */
    private static volatile boolean used;

    private NativeAccess() {}

    // ───── 擁有權檢查沒有通過時呼叫，回傳 false 就照原本的方式丟出例外 ─────

    public static boolean claim(final ServerLevel world, final int chunkX, final int chunkZ) {
        return claim(() -> RegionAccess.claim(world, chunkX, chunkZ));
    }

    public static boolean claim(final ServerLevel world, final int fromChunkX, final int fromChunkZ, final int toChunkX, final int toChunkZ) {
        return claim(() -> RegionAccess.claim(world, fromChunkX, fromChunkZ, toChunkX, toChunkZ));
    }

    public static boolean claim(final Entity entity) {
        return claim(() -> RegionAccess.claim(entity));
    }

    static boolean claim(final BooleanSupplier access) {
        if (used && Thread.currentThread() instanceof final TickThread thread && thread.lightcone$plugins.lent) {
            ++thread.lightcone$plugins.claims;
            if (thread.lightcone$plugins.goal != null) {
                thread.lightcone$plugins.goal.used();
            }
            return attempt(thread.lightcone$plugins, access); // 已經取得過，不必再查是誰
        }
        return access.getAsBoolean() || begin() && attempt(PluginContext.current(), access);
    }

    /** 等不到時回傳 false，由呼叫者照原本的方式丟出例外：外掛只會接住原本就會看到的那一種。 */
    static boolean attempt(final PluginContext context, final BooleanSupplier access) {
        if (!context.lent || context.depth != 0) {
            return access.getAsBoolean(); // 外層是排隊的外掛，和它自己存取相同
        }
        if (refuses(context)) {
            return false;
        }
        final boolean gaveUp = context.gaveUp;
        context.gaveUp = false; // 正在做完之前就開始的操作
        final boolean finishing = gaveUp || PluginCalls.GATE.overtakes() != context.overtakes;
        final long limit = finishing ? PluginCalls.GATE.replaceLimit(FINISH_LIMIT_NANOS) : 0L;
        try {
            return access.getAsBoolean() && !refuses(context);
        } catch (final CrossRegionConflictException _) {
            giveUp(context);
            return false;
        } finally {
            context.gaveUp |= gaveUp;
            if (finishing) {
                PluginCalls.GATE.replaceLimit(limit);
            }
        }
    }

    static void giveUp(final PluginContext context) {
        context.gaveUp = true;
        if (context.gaveUpAt == null) {
            context.gaveUpAt = Thread.currentThread().getStackTrace();
        }
    }

    /** 權杖轉走過之後，外掛不可以再碰借來的區域。核心在那之前就開始的操作要做完，所以先等對方歸還。 */
    static boolean lost(final PluginContext context) {
        if (PluginCalls.GATE.overtakes() == context.overtakes) {
            return false;
        }
        if (refuses(context)) {
            return true;
        }
        PluginCalls.GATE.checkOwned();
        return false;
    }

    /**
     * 等不到，或權杖因為鎖的循環轉走過，之後都不可以再有新的存取：別人可能動過這個工作先前確認過的東西。在那之前就已經
     * 開始的核心操作例外，例如箱子裡的物品掉到一半，停在中間會弄丟剩下的。這時對方只是先做完手上的工作，等得到。
     */
    private static boolean refuses(final PluginContext context) {
        final int overtakes = PluginCalls.GATE.overtakes() - context.overtakes;
        if (overtakes == 0 && !context.gaveUp) {
            return false;
        }
        final Operation current = Operation.find();
        if (current == null) {
            return context.gaveUp; // 外掛已經結束，核心正在做剩下的步驟
        }
        if (context.gaveUp && !current.isOngoing(context.gaveUpAt)) {
            return true;
        }
        final List<StackTraceElement[]> stacks = PluginCalls.GATE.overtakenStacks();
        if (stacks.size() < overtakes) {
            return true;
        }
        for (int i = stacks.size() - overtakes; i < stacks.size(); ++i) {
            if (!current.isOngoing(stacks.get(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 目前正在執行、由外掛發動的核心呼叫。
     *
     * @param frames 目前的呼叫堆疊，最近的呼叫在最前面
     * @param plugin 最靠近的外掛在第幾個，它前面那一個就是被呼叫的核心方法
     */
    private record Operation(List<StackWalker.StackFrame> frames, int plugin) {

        // 反射的呼叫也要算進去，才能和 Thread.getStackTrace 逐一對照
        private static final StackWalker WALKER = StackWalker.getInstance(
            Set.of(StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_REFLECT_FRAMES));

        /** @return 堆疊上沒有外掛時是 {@code null} */
        static @Nullable Operation find() {
            final List<StackWalker.StackFrame> frames = WALKER.walk(java.util.stream.Stream::toList);
            for (int i = 0; i < frames.size(); ++i) {
                if (PluginTiers.ownerOf(frames.get(i).getDeclaringClass()) != null) {
                    return new Operation(frames, i);
                }
            }
            return null;
        }

        /**
         * 記錄 {@code earlier} 的時候這個呼叫是不是已經開始了：從最外層到外掛都停在同一行，而且呼叫的是同一個方法。
         * 外掛在同一行重複呼叫同一個方法時分不出是第幾次，一律當成同一個。
         */
        boolean isOngoing(final StackTraceElement[] earlier) {
            final int shift = earlier.length - this.frames.size();
            if (this.plugin == 0 || this.plugin - 1 + shift < 0) {
                return false;
            }
            for (int i = this.frames.size() - 1; i >= this.plugin; --i) {
                if (!isSameMethod(this.frames.get(i), earlier[i + shift]) || this.frames.get(i).getLineNumber() != earlier[i + shift].getLineNumber()) {
                    return false;
                }
            }
            return isSameMethod(this.frames.get(this.plugin - 1), earlier[this.plugin - 1 + shift]);
        }

        private static boolean isSameMethod(final StackWalker.StackFrame frame, final StackTraceElement earlier) {
            return frame.getMethodName().equals(earlier.getMethodName()) && frame.getClassName().equals(earlier.getClassName());
        }
    }

    /**
     * 外掛不經過 Bukkit、直接呼叫核心的方法操作別的區域的玩家：先取得他的區域。沒有取得的話，核心會當成他被處理函式
     * 傳走而略過，外掛不會收到例外。
     *
     * <p>不借用區域時照 Folia 的做法往下執行，由核心原本的檢查丟出例外。
     *
     * @return 可以往下執行；這個工作單位裡真的被傳走，或不是外掛呼叫的，回傳 false
     */
    static boolean reached(final ServerPlayer player) {
        if (!(Thread.currentThread() instanceof final TickThread thread)) {
            return false;
        }
        final PluginContext context = thread.lightcone$plugins;
        // 沒有啟用協調器時不區分工作單位，以前的傳送不可以算在這次
        final boolean active = PluginTiers.isActive();
        final boolean borrows = active && LightConeConfig.get().plugins.borrowRegions();
        if (borrows && !context.inUnit || active && departedNow(context, player.lightcone$departure)) {
            return false;
        }
        // 核心自己碰到時不可以取得：對方可能是在等待期間被別人移走的
        return Caller.find() != null && (!borrows || claim(player) && TickThread.isTickThreadFor(player));
    }

    /** 玩家是不是在這個工作單位裡離開的。 */
    static boolean departedNow(final PluginContext context, final PluginContext.@Nullable Departure departure) {
        return departure != null && departure.context() == context && departure.unit() == context.unit;
    }

    /**
     * 讓目前的工作單位可以存取別的區域。途中不可以停下來等權杖：那段期間別人可以存取這個區域，核心或外掛先前確認過的東西就
     * 不算數了，而單獨執行時這個區域不會有別人來碰。只會用 {@link PluginGate#awaitToken} 短暫等一下，見那裡的說明。拿不到時
     * 也記下入口，下一次在開始之前先取得。
     *
     * @return 不是外掛造成的、現在不能等待，或等不到權杖時是 false
     */
    static boolean begin() {
        if (!PluginTiers.isActive() || !(Thread.currentThread() instanceof final TickThread thread) || !LightConeConfig.get().plugins.borrowRegions()) {
            return false;
        }
        final PluginContext context = thread.lightcone$plugins;
        if (context.lent || context.gaveUp || !context.inUnit || context.areaLocks != 0) {
            return false;
        }
        final Caller caller = Caller.find();
        if (caller == null) {
            return false; // 核心自己的錯誤要照樣丟出
        }
        final long start = Entrance.clock.getAsLong();
        final Entrance entrance = remember(context, caller);
        PluginCalls.GATE.recordOvertakes();
        if (context.depth == 0) { // 不是 0 時，外層排隊的外掛已經持有權杖
            final boolean held = PluginCalls.GATE.hasToken();
            if (!PluginCalls.GATE.tryKeepToken(caller.plugin, WAIT_LIMIT_NANOS) && !awaitToken(context, caller, entrance, start)) {
                return false;
            }
            if (!held) {
                PluginTick.acquired(context);
            }
            context.plugin = caller.plugin;
        }
        context.lent = true;
        used = true;
        return true;
    }

    /**
     * @param entrance 已經記下的生物行為；其他入口要等結束時才知道
     * @param called 記下之前的時間
     */
    private static boolean awaitToken(final PluginContext context, final Caller caller, final @Nullable Entrance entrance, final long called) {
        final MidwayWaits waits = caller.known ? MidwayWaits.KNOWN : MidwayWaits.UNKNOWN;
        if (context.midwayWait <= 0L || waits.isResting(caller.plugin)) {
            return false;
        }
        final boolean fair = context.midwayWait >= MIDWAY_WAIT_NANOS / 2L; // 前面已經等掉大半的，等不到不代表平常也是
        final long start = System.nanoTime();
        final PluginGate.Awaited result = PluginCalls.GATE.awaitToken(caller.plugin, WAIT_LIMIT_NANOS, context.midwayWait);
        context.midwayWait -= System.nanoTime() - start;
        if (result == PluginGate.Awaited.KEPT) {
            waits.reached(caller.plugin);
        } else if (result == PluginGate.Awaited.TIMED_OUT && fair) {
            if (caller.known) {
                context.missed = caller.plugin;
                context.missedAt = called;
                MidwayWaits.forgive(context, entrance);
            } else {
                waits.missed(caller.plugin, called);
            }
        }
        return result == PluginGate.Awaited.KEPT;
    }

    /**
     * 要同步載入的區塊屬於借來的區域。載入期間核心會檢查別的位置，照一般的規則會換回原本的區域，借來的區域就沒有人執行
     * 載入工作，永遠等不到，所以要在 {@link #perform} 裡等。取不到時回傳 false，由呼叫者照原本的方式丟出例外。
     */
    static boolean mustVisit(final ServerLevel world, final int chunkX, final int chunkZ) {
        if (!(Thread.currentThread() instanceof final TickThread thread)) {
            return false;
        }
        final PluginContext context = thread.lightcone$plugins;
        if (context.depth != 0 || !context.inUnit) {
            return false;
        }
        final var region = world.regioniser.getRegionAtUnsynchronised(chunkX, chunkZ);
        return (region == null || region != context.home) && claim(world, chunkX, chunkZ);
    }

    /**
     * 核心即將改變別的區域的狀態：是不是標示支援的外掛要求的。是的話要先取得，取不到就在改變之前丟出例外。
     *
     * <p>這時不看現在能不能取得：已經放棄或拿著區塊系統的鎖時也要丟出例外。
     */
    public static boolean isCalling() {
        return PluginTiers.isActive() && Thread.currentThread() instanceof TickThread && !PluginContext.inPluginCode()
            && LightConeConfig.get().plugins.borrowRegions() && Caller.find() != null;
    }

    /** 要做的事需要停住所有區域，包括全域區域。@return 不是標示支援的外掛要求的，或現在取不到時是 false */
    public static boolean claimAll() {
        return isCalling() && claim(RegionAccess::claimGlobal);
    }

    /**
     * 需要的區域都已經取得，由核心替外掛做完一段工作，期間的規則和排隊的外掛相同。工作裡又需要等別的區域而等不到時，
     * 外掛接到的例外和其他存取相同。
     */
    public static <T> T perform(final Supplier<T> work) {
        final PluginContext context = PluginContext.current();
        StackRoom.ensure(++context.turns);
        final int mode = context.mode;
        final boolean outermost = context.depth == 0;
        context.mode = mode & ~PluginContext.SUSPENDED;
        if (++context.depth == 1) {
            ++context.task;
            MainThread.entered(context);
        }
        try {
            return work.get();
        } catch (final CrossRegionConflictException conflict) {
            if (!outermost) {
                throw conflict;
            }
            giveUp(context);
            throw NotOwnedException.report("Cannot finish touching another region", conflict.getMessage());
        } finally {
            context.mode = mode;
            if (--context.depth == 0) {
                MainThread.exited(context);
            }
        }
    }

    /**
     * @param plugin 最靠近的外掛
     * @param plugins 堆疊上的每一個外掛，最靠近的在最前面。工作可能是別的外掛排的，再呼叫函式庫外掛去存取
     * @param goal 由生物的行為直接造成時，是哪個外掛的行為；否則是 {@code null}。行為觸發的事件裡的監聽者不算，由 {@link ActionHold} 處理
     * @param brain 由 Brain 的行為或感測器直接造成時，存取寫在哪個類別裡
     * @param known 是由記得住的入口執行的：工作、監聽者、指令、外掛的實體，或生物的行為
     */
    private record Caller(String plugin, String where, Set<String> plugins, @Nullable String goal, @Nullable Class<?> brain, boolean known) {

        private static final String SCHEDULERS = FoliaRegionScheduler.class.getPackageName();

        private static boolean runsEntrances(final Class<?> type) {
            return type == RegisteredListener.class || type == Commands.class || type == PluginEntities.class || type.getPackageName().equals(SCHEDULERS);
        }

        static Caller find() {
            return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
                final Set<String> plugins = new LinkedHashSet<>();
                String plugin = null;
                String where = null;
                String nearest = null;
                Class<?> type = null;
                String goal = null;
                Class<?> brain = null;
                boolean direct = true; // 還沒走到任何事件、行為或 Brain
                boolean known = false;
                for (final var each = frames.iterator(); each.hasNext(); ) {
                    final StackWalker.StackFrame frame = each.next();
                    known |= runsEntrances(frame.getDeclaringClass());
                    if (frame.getDeclaringClass() == RegisteredListener.class) {
                        direct = false;
                        continue;
                    }
                    if (direct && plugin != null) {
                        if (frame.getDeclaringClass() == WrappedGoal.class) {
                            goal = nearest;
                            direct = false;
                        } else if (frame.getDeclaringClass() == Brain.class) {
                            brain = type;
                            direct = false;
                        }
                    }
                    final PluginMeta owner = PluginTiers.ownerOf(frame.getDeclaringClass());
                    if (owner != null) {
                        nearest = owner.getName();
                        type = frame.getDeclaringClass();
                        plugins.add(nearest);
                        if (plugin == null) {
                            plugin = nearest;
                            where = frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber();
                        }
                    }
                }
                return plugin == null ? null : new Caller(plugin, where, plugins, goal, brain, known || goal != null || brain != null);
            });
        }
    }

    /** @return 這次記下的生物行為；沒有時是 {@code null} */
    private static @Nullable Entrance remember(final PluginContext context, final Caller caller) {
        ++context.claims; // 工作、監聽者與指令結束時才知道是哪一個，見 afterTask
        remembered = true;
        Entrance entrance = null;
        if (caller.goal != null && context.goal != null) {
            entrance = context.goal.borrowed(caller.goal);
        }
        if (caller.brain != null) {
            entrance = GOAL_KINDS.get(caller.brain).borrowed(PluginTiers.ownerOf(caller.brain).getName());
        }
        // 標示支援的外掛直接呼叫排隊的外掛，由後者存取時，要改成排隊的是前者
        final String plugin = caller.plugins.stream().filter(name -> !PluginTiers.isQueuedName(name)).findFirst().orElse(null);
        if (plugin != null && LightConeConfig.get().plugins.suggestQueued() && REPORTED.add(plugin)) {
            LOGGER.warn("外掛 {} 標示支援區域執行緒，卻在不屬於那個位置的執行緒上存取世界（{}）。Folia 會丟出例外，這裡改成暫時停住其他區域讓它做完。"
                + "第一次可能仍會看到一次例外，之後會這樣做的那些工作、指令與監聽者會和排隊執行的外掛輪流執行，次數多時會變慢。請回報給外掛作者。"
                + "想避免第一次的例外，或它還有功能不正常，可以在 config/lightcone.yml 的 plugins.queued 加入 \"{}\" 後重新啟動，改為排隊執行",
                plugin, caller.where, plugin);
        }
        return entrance;
    }

    // ───── 開始之前先取得權杖 ─────

    /**
     * 執行外掛排的工作之前呼叫。這時還沒有做到一半的操作。
     *
     * @param run 外掛交給排程器的物件
     * @return 是否等過；是的話要重新確認對象還在
     */
    public static boolean beforeTask(final Plugin plugin, final Object run) {
        return Entrance.anyTask() && holdTask(run, plugin.getName());
    }

    /** 呼叫外掛產生的子類別之前呼叫，排隊的外掛也在這時取得權杖。回傳值和 {@link #beforeTask} 相同。 */
    static boolean beforeObject(final Object target, final @Nullable PluginMeta owner) {
        return Entrance.anyTask() && owner != null && !PluginTiers.isQueued(owner) && holdTask(target, owner.getName());
    }

    private static boolean holdTask(final Object run, final String plugin) {
        boolean waited = false;
        Entrance entrance;
        do {
            entrance = Entrance.task(run, plugin);
            waited |= hold(entrance);
        } while (entrance != null && !entrance.borrows()); // 剛剛忘記了這一層，外層可能還記著
        return waited;
    }

    /** 這條執行緒到目前為止有幾次要求別的區域。只用來比較前後是否相同，差別就是這段期間執行的入口造成的。 */
    public static int claims() {
        return Thread.currentThread() instanceof final TickThread thread ? thread.lightcone$plugins.claims : 0;
    }

    /**
     * 外掛排的工作結束後呼叫，途中存取過別的區域就記住它。
     *
     * @param before 執行之前的 {@link #claims}
     */
    public static void afterTask(final Plugin plugin, final Object run, final int before) {
        if (claims() != before && !PluginTiers.isQueued(plugin)) {
            MidwayWaits.forgive(PluginContext.current(), Entrance.taskBorrowed(run, plugin.getName(), plugin));
        }
    }

    /**
     * 外掛產生的子類別執行完後呼叫。
     *
     * @param before 執行之前的 {@link #claims}
     */
    static void afterObject(final Object target, final int before) {
        if (claims() == before) {
            return;
        }
        final PluginMeta owner = PluginTiers.ownerOf(target.getClass());
        if (owner != null && !PluginTiers.isQueued(owner)) {
            MidwayWaits.forgive(PluginContext.current(), Entrance.taskBorrowed(target, owner.getName(), null));
        }
    }

    /**
     * 每個監聽者結束後呼叫。事件裡又觸發事件時，每一層的核心操作都還沒做完，所以外層的監聽者也要記住。
     *
     * @param before 執行之前的 {@link #claims}
     * @return 現在的 {@link #claims}，交給下一個監聽者
     */
    public static int afterListener(final RegisteredListener listener, final int before) {
        final int claims = claims();
        if (claims != before && !PluginTiers.isQueued(listener)) {
            MidwayWaits.forgive(PluginContext.current(),
                Entrance.objectBorrowed(listener, Entrance.Use.LISTENER, listener.getPlugin().getName(), listener.getPlugin()));
        }
        return claims;
    }

    /** 外掛停用之後呼叫。它的名稱之後可能由重新載入的外掛使用，不可以沿用先前記住的。 */
    static void forget(final Plugin plugin) {
        Entrance.forgetAll(plugin.getName());
        MidwayWaits.forgetAll(plugin.getName());
    }

    // ───── 生物的行為 ─────

    /** 一種外掛行為或感測器，每個類別一份。 */
    public static final class GoalKind {
        /** 直接存取過別的區域才有。 */
        private volatile @Nullable Entrance entrance;

        private GoalKind() {}

        /** 這一種行為直接存取過別的區域，而且還沒有忘記。 */
        public boolean borrows() {
            final Entrance entrance = this.entrance;
            return entrance != null && entrance.borrows();
        }

        private void used() {
            final Entrance entrance = this.entrance;
            if (entrance != null) {
                entrance.used();
            }
        }

        private Entrance borrowed(final String plugin) {
            Entrance entrance = this.entrance;
            if (entrance == null) {
                synchronized (this) {
                    entrance = this.entrance;
                    if (entrance == null) {
                        this.entrance = entrance = new Entrance(plugin, Entrance.Use.MOB);
                    }
                }
            }
            entrance.borrowed(null);
            return entrance;
        }
    }

    /** @return 核心自己的行為是 {@code null} */
    public static @Nullable GoalKind goalKind(final Object goal) {
        return PluginTiers.isForeign(goal) ? GOAL_KINDS.get(goal.getClass()) : null;
    }

    /**
     * 執行外掛的行為之前呼叫，途中存取別的區域時才知道是哪一種。
     *
     * @return 外層的行為，結束時交給 {@link #exitGoal}
     */
    public static @Nullable GoalKind enterGoal(final GoalKind kind) {
        if (!(Thread.currentThread() instanceof final TickThread thread)) {
            return null;
        }
        final GoalKind outer = thread.lightcone$plugins.goal;
        thread.lightcone$plugins.goal = kind;
        return outer;
    }

    public static void exitGoal(final @Nullable GoalKind outer) {
        if (Thread.currentThread() instanceof final TickThread thread) {
            thread.lightcone$plugins.goal = outer;
        }
    }

    /**
     * 行為或感測器屬於標示支援的外掛時，把它的類別加進 {@code kinds}。給 Brain 登記時使用。
     *
     * <p>存取可能寫在外掛自己的父類別裡，而呼叫堆疊只看得到寫在哪裡，所以父類別也要加。
     */
    public static @Nullable Set<GoalKind> withNative(final @Nullable Set<GoalKind> kinds, final Object behavior) {
        final PluginMeta owner = PluginTiers.isForeign(behavior) ? PluginTiers.ownerOf(behavior.getClass()) : null;
        if (owner == null || PluginTiers.isQueued(owner)) {
            return kinds;
        }
        final Set<GoalKind> all = kinds == null ? new HashSet<>() : kinds;
        for (Class<?> type = behavior.getClass(); type != null && PluginTiers.ownerOf(type) != null; type = type.getSuperclass()) {
            all.add(GOAL_KINDS.get(type));
        }
        return all;
    }

    /** 有沒有任何生物的行為試過存取別的區域。 */
    static boolean mobsBorrow() {
        return Entrance.anyMob();
    }

    /**
     * 有生物的行為試過存取別的區域，在牠的 tick 開始之前呼叫。拿著權杖的人可能正在等這個區域做完某件事，而生物很多，所以等不到
     * 一次之後，這個區域的這個 tick 不再等，照原本的方式在途中嘗試。
     *
     * @return 是否等過；是的話要重新確認牠還在
     */
    static boolean beforeGoals(final GoalKind kind) {
        if (!(Thread.currentThread() instanceof final TickThread thread) || thread.lightcone$plugins.missedGoals) {
            return false;
        }
        final boolean waited = hold(kind.entrance);
        thread.lightcone$plugins.missedGoals = waited && !PluginCalls.GATE.hasToken();
        return waited;
    }

    /** @return {@code kinds} 裡存取過別的區域的那一種；沒有時是 {@code null} */
    static @Nullable GoalKind borrower(final @Nullable Set<GoalKind> kinds) {
        if (kinds != null) {
            for (final GoalKind kind : kinds) {
                if (kind.borrows()) {
                    return kind;
                }
            }
        }
        return null;
    }

    /**
     * 全域區域的工作結束後呼叫，代替 {@link #afterTask}。工作之間沒有安全點，拿著權杖的做完就歸還，不讓後面的工作一直停住其他
     * 區域。
     */
    public static void afterGlobalTask(final Plugin plugin, final Object run, final int before) {
        afterTask(plugin, run, before);
        if (remembered && (claims() != before || PluginCalls.GATE.isKept())) {
            RegionAccess.safepoint();
        }
    }

    /** 有沒有外掛試過存取別的區域。 */
    static boolean isRemembered() {
        return remembered;
    }

    /** 等不到時照常執行：可能正是持有的人在等這個工作做完。之後需要時再試，拿不到就照原本丟出例外。 */
    static boolean hold(final @Nullable Entrance entrance) {
        if (entrance == null || !entrance.borrows() || !(Thread.currentThread() instanceof final TickThread thread) || !LightConeConfig.get().plugins.borrowRegions()) {
            return false;
        }
        final PluginContext context = thread.lightcone$plugins;
        if (context.depth != 0 || !context.inUnit || context.areaLocks != 0 || PluginCalls.GATE.hasToken() || entrance.skips()) {
            return false;
        }
        final boolean waited = PluginCalls.waited(context, PluginCalls.GATE.keepToken(entrance.plugin, WAIT_LIMIT_NANOS));
        if (PluginCalls.GATE.hasToken()) {
            PluginTick.acquired(context);
            entrance.acquired(context);
            if (context.retained) {
                // 等待期間自己的區域被存取過，已經停住別的區域：之後的存取不會經過 begin，要在這裡記成外掛取得的，
                // 才會換回原本的區域，等不到時也才會丟出外掛看得懂的例外
                context.lent = true;
                used = true;
            }
        }
        return waited;
    }

    /**
     * 外掛停下來等別人的期間，別人前進過，而現在已經拿回權杖，當成剛取得。之前存取過別的區域的也可以繼續：和權杖因為鎖的循環轉走不同，
     * 是外掛自己要停下來等的，本來就知道別人會前進；而且它可能從別的區域拿走了東西，不讓它放回去就不見了。
     *
     * @param before 停下來等之前的 {@link PluginGate#overtakes}
     */
    static void resumed(final PluginContext context, final String plugin, final int before) {
        if (context.lent) {
            if (before == context.overtakes) { // 在這之前就因為鎖的循環轉走過的，照樣不可以
                context.overtakes = PluginCalls.GATE.overtakes();
                PluginCalls.GATE.extendLimit(FINISH_LIMIT_NANOS);
            }
            return;
        }
        PluginTick.acquired(context);
        if (context.retained) {
            context.lent = true; // 和 hold 相同
            used = true;
            context.plugin = plugin;
        }
    }

    // ───── 核心 ─────

    /**
     * 外掛的程式碼結束後呼叫，把目前區域換回來。只能用在開始之前還沒取得過別的區域的呼叫，否則會換錯；已經取得過的由
     * {@link PluginCalls#enter} 與 {@link PluginCalls#enterEvent} 記下當時的區域。
     */
    public static void comeBack() {
        if (!PluginTiers.isActive() || !(Thread.currentThread() instanceof final TickThread thread)) {
            return;
        }
        final PluginContext context = thread.lightcone$plugins;
        if (context.homeClosed) {
            WorldUnloadedException.check();
        }
        if (context.depth == 0 && context.retained && TickRegionScheduler.getCurrentRegion() != context.home) {
            TickRegionScheduler.lightcone$switchRegion(context.home, null);
        }
    }

    /** 隨便一個會在事件途中等待的監聽者；沒有時是 {@code null}。 */
    static @Nullable Entrance anyListener() {
        return Entrance.anyListener();
    }

    /** 是否有外掛會在事件途中等待。 */
    static boolean waitsInEvents() {
        return Entrance.anyListener() != null;
    }

    /** 這個監聽者可能在事件途中等待：動作要和有排隊的監聽者時一樣，在讀取狀態之前先取得權杖。 */
    static boolean waitsIn(final RegisteredListener listener) {
        final Entrance entrance = waitsInEvents() ? Entrance.object(listener) : null;
        return entrance != null && entrance.borrows();
    }
}
