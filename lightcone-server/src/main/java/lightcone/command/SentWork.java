package lightcone.command;

import ca.spottedleaf.common.util.ThrowUtil;
import com.mojang.logging.LogUtils;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import lightcone.plugin.CrossRegionConflictException;
import lightcone.world.WorldUnloadedException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * 指令交給別的區域、還沒做的工作，依來源分開記。
 *
 * <p>有些指令交給對象所在的區域就結束，有些要停住其他區域當場做完。同一個來源連續輸入這兩種時，後面的當場做完之前要先
 * {@link #finish}，否則先輸入的 {@code clear} 會比較晚生效，清掉後面的 {@code loot give} 剛給的東西。
 *
 * <p>交出去的多半會照順序輪到，要先載入區塊的例外：載入的時間不一定，所以範圍重疊的由 {@link #start} 等前面的做完才交出去。
 */
public final class SentWork {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Step[] NONE = {};

    /** 每個來源還沒做完的。內容只在這個 map 的 compute 裡存取。 */
    private final ConcurrentHashMap<Object, Sent> waiting = new ConcurrentHashMap<>();
    private final AtomicLong added = new AtomicLong();
    /** 這條執行緒接下來要交出去的，由最外層的 {@link #handOver} 依序交。 */
    private final ThreadLocal<ArrayDeque<Runnable>> starting = new ThreadLocal<>();

    /**
     * 會動到的地方。
     *
     * @param owner 所在的世界；不是方塊時是實體之類的對象，範圍都是 0
     * @param loads 要先等區塊載入，不會照交出去的順序輪到
     */
    public record Place(Object owner, int minX, int maxX, int minZ, int maxZ, boolean loads) {

        public static Place of(final Object owner) {
            return new Place(owner, 0, 0, 0, 0, false);
        }

        private boolean meets(final Place other) {
            return this.owner == other.owner
                && this.minX <= other.maxX && other.minX <= this.maxX && this.minZ <= other.maxZ && other.minZ <= this.maxZ;
        }

        /** 其中一個要先載入區塊，而且範圍重疊時，不照順序等的話可能反過來。 */
        private boolean mayPass(final Place other) {
            return (this.loads || other.loads) && this.meets(other);
        }
    }

    /** 都依輸入順序。 */
    private static final class Sent {

        private final LinkedHashSet<Step> all = new LinkedHashSet<>();
        /** 其中要先載入區塊的，通常只有幾件。 */
        private final LinkedHashSet<Step> loading = new LinkedHashSet<>();
    }

    /** 交出去的一件事。對象所在的區域輪到，或同一個來源後面的指令需要它，先到的執行；只執行一次。 */
    public final class Step implements Runnable {

        private final Object source;
        private final Place place;
        private final BooleanSupplier access;
        private final Runnable run;
        private final AtomicBoolean taken = new AtomicBoolean();
        /** 同一個來源裡，後輸入的比較大。 */
        private long order;
        /** 等這件做完才交出去的；做完之後是 {@code null}。 */
        private @Nullable List<Runnable> next = new ArrayList<>(0);

        private Step(final Object source, final Place place, final BooleanSupplier access, final Runnable run) {
            this.source = source;
            this.place = place;
            this.access = access;
            this.run = run;
        }

        @Override
        public void run() {
            this.run(this.run);
        }

        /** @return 現在可以執行。對方做到一半的留給它所在的區域；對象已經不在的由它的排程器通知 */
        private boolean isAccessible() {
            try {
                return this.access.getAsBoolean();
            } catch (final CrossRegionConflictException ex) {
                return false; // 還沒動到任何狀態
            }
        }

        /** @param run 和交出去的是同一件事，但使用現在才知道的資料 */
        public void run(final Runnable run) {
            if (this.take()) {
                try {
                    run.run();
                } finally {
                    this.finished();
                }
            }
        }

        /** @return 還沒有人執行；之後也不會再執行 */
        public boolean drop() {
            if (!this.take()) {
                return false;
            }
            this.finished();
            return true;
        }

        private boolean take() {
            if (!this.taken.compareAndSet(false, true)) {
                return false;
            }
            SentWork.this.waiting.computeIfPresent(this.source, (key, sent) -> {
                sent.all.remove(this);
                sent.loading.remove(this);
                return sent.all.isEmpty() ? null : sent;
            });
            return true;
        }

        /** @return 還沒做完，做完時會執行 {@code next} */
        private boolean follow(final Runnable next) {
            synchronized (this.taken) {
                if (this.next == null) {
                    return false;
                }
                this.next.add(next);
                return true;
            }
        }

        private void finished() {
            final List<Runnable> next;
            synchronized (this.taken) {
                next = this.next;
                this.next = null;
            }
            if (next != null && !next.isEmpty()) {
                SentWork.this.handOver(() -> SentWork.this.starting.get().addAll(next));
            }
        }
    }

    /**
     * @param access 提早執行之前，在獨占下取得對象；對象已經不在時回傳 {@code false}，對方做到一半時丟出
     *     {@link CrossRegionConflictException}
     */
    public Step add(final Object source, final Place place, final BooleanSupplier access, final Runnable run) {
        final Step step = new Step(source, place, access, run);
        this.waiting.compute(source, (key, before) -> {
            final Sent sent = before == null ? new Sent() : before;
            step.order = this.added.incrementAndGet();
            sent.all.add(step);
            if (place.loads) {
                sent.loading.add(step);
            }
            return sent;
        });
        return step;
    }

    /** @return 同一個來源前面還有沒做完的，現在就做的話順序可能反過來 */
    public boolean mustFollow(final Object source, final Place place) {
        for (final Step earlier : this.steps(source, !place.loads)) {
            if (earlier.place.mayPass(place)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把 {@link #add} 記下的交出去。順序可能反過來時，等前面的做完才交。
     *
     * @param send 交給所在的區域
     */
    public void start(final Step step, final Runnable send) {
        if (step.taken.get()) {
            return;
        }
        final Step[] steps = this.steps(step.source, !step.place.loads);
        for (int i = steps.length - 1; i >= 0; --i) { // 從最近的開始：重疊的多半一個接一個，前一個做完時更早的也都做完了
            final Step earlier = steps[i];
            if (earlier.order < step.order && earlier.place.mayPass(step.place) && earlier.follow(() -> this.start(step, send))) {
                return;
            }
        }
        send.run();
    }

    /** 執行期間接著可以交出去的，結束時才依序交：前面的當場就做完時，一層一層往下呼叫會用完堆疊。 */
    private void handOver(final Runnable work) {
        if (this.starting.get() != null) {
            work.run();
            return;
        }
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        this.starting.set(queue);
        Throwable failed = null;
        try {
            for (Runnable run = work; run != null; run = queue.poll()) {
                try {
                    try {
                        run.run();
                    } catch (final Exception ex) {
                        WorldUnloadedException.rethrow(ex);
                        LOGGER.error("執行先前輸入的指令時發生錯誤", ex);
                    }
                } catch (final Throwable ex) { // 其他的還是要交出去，否則後面動到同一個地方的會一直等
                    failed = failed == null ? ex : failed;
                }
            }
        } finally {
            this.starting.remove();
        }
        if (failed != null) {
            ThrowUtil.throwUnchecked(failed);
        }
    }

    /** 在獨占下依輸入順序做完這個來源交出去的。對方做到一半的，和後面會動到同一個地方的，留給它所在的區域。 */
    public void finish(final Object source) {
        if (!this.isEmpty()) {
            this.handOver(() -> this.finishAll(source));
        }
    }

    private void finishAll(final Object source) {
        final List<Place> left = new ArrayList<>(0);
        for (final Step step : this.steps(source, false)) {
            try {
                if (left.stream().noneMatch(step.place::meets) && step.isAccessible()) {
                    step.run();
                } else {
                    left.add(step.place);
                }
            } catch (final Exception ex) {
                WorldUnloadedException.rethrow(ex);
                step.drop();
                LOGGER.error("執行先前輸入的指令時發生錯誤", ex);
            }
        }
    }

    /** 對象所在的世界卸載之後呼叫：不會再有區域輪到它們。 */
    public void forget(final Predicate<Object> gone) {
        for (final Object source : this.waiting.keySet()) {
            final Step[] steps = this.steps(source, false);
            for (int i = steps.length - 1; i >= 0; --i) { // 從後面開始，後面的才不會因為前面的取消而交給已經關閉的世界
                if (gone.test(steps[i].place.owner)) {
                    steps[i].drop();
                }
            }
        }
    }

    /** 沒有任何來源在等。 */
    boolean isEmpty() {
        return this.waiting.isEmpty();
    }

    /** @param loading 只要其中要先載入區塊的 */
    private Step[] steps(final Object source, final boolean loading) {
        final Step[][] found = {NONE};
        if (!this.isEmpty()) {
            this.waiting.computeIfPresent(source, (key, sent) -> {
                found[0] = (loading ? sent.loading : sent.all).toArray(NONE);
                return sent;
            });
        }
        return found[0];
    }
}
