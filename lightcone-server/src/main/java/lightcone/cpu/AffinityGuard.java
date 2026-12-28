package lightcone.cpu;

import java.io.IOException;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import lightcone.cpu.ThreadTimes.Kind;
import lightcone.cpu.ThreadTimes.Times;
import lightcone.cpu.ThreadTimes.Tracked;

/**
 * 綁定與解除執行緒，並定期檢查。和作業系統有關的部分都由外面提供，可以單獨測試。
 *
 * <p>新執行緒會繼承建立者的範圍。外掛或執行緒池從區域執行緒建立的執行緒不該被限制，所以每次檢查都會找出這些執行緒並還原。
 */
final class AffinityGuard {

    private final BindingLayout layout;
    /** 這個程序可以使用的處理器。執行中改變的話就停用綁定，這裡換成新的範圍。 */
    private BitSet all;
    private final ThreadBinder binder;
    private final Supplier<Map<Long, Tracked>> tracked;
    private final Supplier<Collection<Long>> everyThread;
    private final LongFunction<Times> times;
    private final Consumer<String> log;

    private final WaitWatch watch = new WaitWatch();
    /** 我們會設定的範圍。 */
    private final Set<BitSet> ours = new HashSet<>();
    /** 開始之前就自己選了同樣範圍的執行緒，不去動它。 */
    private final Set<Long> foreign = new HashSet<>();
    private final Map<Long, BitSet> bound = new HashMap<>();
    private Map<Long, Times> previous = Map.of();
    private volatile boolean active = true;
    private volatile boolean anyBound;
    private boolean extraLogged;
    private boolean closed;
    private String released = "";

    AffinityGuard(final BindingLayout layout, final BitSet all, final ThreadBinder binder, final Supplier<Map<Long, Tracked>> tracked,
                  final Supplier<Collection<Long>> everyThread, final LongFunction<Times> times, final Consumer<String> log) {
        this.layout = layout;
        this.all = all;
        this.binder = binder;
        this.tracked = tracked;
        this.everyThread = everyThread;
        this.times = times;
        this.log = log;
        this.ours.addAll(layout.regionMasks());
        this.ours.addAll(layout.groupMasks());
        this.ours.remove(all);
        for (final long thread : everyThread.get()) {
            if (this.inherited(thread)) {
                this.foreign.add(thread);
            }
        }
    }

    /** 大約每秒呼叫一次。 */
    synchronized void step(final long elapsedNanos) {
        if (this.closed) {
            return;
        }
        if (!this.active) {
            if (this.watch.retry()) {
                this.active = true;
                this.released = "";
                this.log.accept("再次把區域執行緒綁定到指定的核心");
            } else {
                this.restoreInherited();
                return;
            }
        }
        if (this.changedOutside() || !this.bind()) {
            return;
        }
        this.restoreInherited();
        final double wait = this.watch.check(this.waits(Math.max(1L, elapsedNanos)));
        if (wait > 0.0) {
            this.released = "有執行緒 " + Math.round(wait * 100.0) + "% 的時間在等 CPU";
            this.log.accept("暫時解除核心綁定：" + this.released + "，指定的核心可能有別的程式在用。" + this.watch.cooldown() + " 秒後再試");
            this.release();
        }
    }

    /** @return 是否全部成功；失敗就整個停用 */
    private boolean bind() {
        final Map<Long, Tracked> threads = this.tracked.get();
        this.bound.keySet().retainAll(threads.keySet());
        for (final Map.Entry<Long, Tracked> entry : threads.entrySet()) {
            final long thread = entry.getKey();
            final BitSet mask = this.layout.mask(entry.getValue());
            if (mask == null) {
                if (!this.extraLogged) {
                    this.extraLogged = true;
                    this.log.accept("重新載入設定後另外建立的執行緒不綁定核心，要重新啟動伺服器才會綁定");
                }
                continue;
            }
            if (mask.equals(this.bound.get(thread))) {
                continue;
            }
            try {
                this.binder.set(thread, mask);
                if (!this.binder.get(thread).equals(mask)) {
                    throw new IOException("系統只允許使用其中一部分處理器");
                }
                this.bound.put(thread, mask);
                this.anyBound = true;
            } catch (final IOException ex) {
                if (!this.tracked.get().containsKey(thread)) {
                    continue; // 剛好結束
                }
                this.released = ex.getMessage();
                this.log.accept("停用核心綁定，改由作業系統安排：" + ex.getMessage());
                this.close();
                return false;
            }
        }
        return true;
    }

    /** 可用的處理器或我們設定的範圍被別人改變時，原本的分法已經沒有意義，停用綁定。 */
    private boolean changedOutside() {
        boolean changed = false;
        try {
            final BitSet allowed = this.binder.allowed();
            changed = !allowed.equals(this.all);
            this.all = allowed;
        } catch (final IOException ex) {
            // 讀不到就只看已經綁定的執行緒
        }
        for (final Map.Entry<Long, BitSet> entry : this.bound.entrySet()) {
            changed = changed || !this.stillHas(entry.getKey(), entry.getValue());
        }
        if (changed) {
            this.released = "可以使用的處理器改變了";
            this.log.accept("停用核心綁定，改由作業系統安排：" + this.released + "。重新啟動伺服器後才會再綁定");
            this.close();
        }
        return changed;
    }

    private boolean stillHas(final long thread, final BitSet mask) {
        try {
            return this.binder.get(thread).equals(mask);
        } catch (final IOException ex) {
            return true; // 剛好結束
        }
    }

    private Map<Long, Double> waits(final long elapsedNanos) {
        final Map<Long, Times> current = new HashMap<>();
        final Map<Long, Double> waits = new HashMap<>();
        this.tracked.get().forEach((thread, tracked) -> {
            final Times now = tracked.kind() == Kind.REGION ? this.times.apply(thread) : null;
            if (now == null) {
                return;
            }
            current.put(thread, now);
            final Times before = this.previous.get(thread);
            if (before != null) {
                waits.put(thread, (now.waitNanos() - before.waitNanos()) / (double)elapsedNanos);
            }
        });
        this.previous = current;
        return waits;
    }

    private boolean inherited(final long thread) {
        try {
            return this.ours.contains(this.binder.get(thread));
        } catch (final IOException ex) {
            return false; // 剛好結束
        }
    }

    private void restoreInherited() {
        final Collection<Long> threads = this.everyThread.get();
        this.foreign.retainAll(threads);
        for (final long thread : threads) {
            if (!this.bound.containsKey(thread) && !this.foreign.contains(thread) && this.inherited(thread)) {
                this.restore(thread);
            }
        }
    }

    private void restore(final long thread) {
        try {
            this.binder.set(thread, this.all);
        } catch (final IOException ex) {
            // 剛好結束；如果是不允許設定，原本也不會綁定成功
        }
    }

    private void release() {
        this.active = false;
        this.previous = Map.of();
        this.bound.clear();
        this.restoreInherited(); // 綁定的執行緒現在也算在內；範圍被別人改過的不會動
    }

    /** 全部還原，之後不再綁定。 */
    synchronized void close() {
        this.closed = true;
        this.release();
    }

    /** 沒有停用或暫時解除。 */
    boolean isActive() {
        return this.active;
    }

    /** 至少成功綁定過一條執行緒。 */
    boolean hasBound() {
        return this.anyBound;
    }

    /** 沒有綁定的原因；綁定中是空字串。 */
    synchronized String releasedBecause() {
        return this.released;
    }
}
