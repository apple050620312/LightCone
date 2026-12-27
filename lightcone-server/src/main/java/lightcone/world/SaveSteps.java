package lightcone.world;

import com.mojang.logging.LogUtils;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/** {@link FullSave} 的流程：每個區域各存一次，再補存途中換了區域的玩家。 */
final class SaveSteps<P> {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 同時存檔的停放區段上限。每一段都要暫時接上附近的區域，同時太多會把玩家的區域連在一起。 */
    static final int PARKED_AT_ONCE = 16;

    interface World {

        /** 每個區域目前擁有的區段。 */
        List<LongArrayList> regions();

        boolean isLoaded(long section);

        /** 在擁有這個區段的區域執行。世界先被卸載時改為呼叫 {@code unloaded}，卸載時已經存檔。 */
        void run(long section, Runnable work, Runnable unloaded);

        /** 目前區域擁有的區段。 */
        LongIterator current();

        /** 儲存目前區域的玩家與區塊。 */
        void save();

        /** 不屬於任何區域、但裡面有停放的區塊要存檔的區段。在 {@link #regions} 之前與之後各呼叫一次。 */
        default LongArrayList parked() {
            return new LongArrayList();
        }

        /** 只儲存這個區段的區塊。執行時已經接上附近的區域，那個區域會另外儲存，不必重存。 */
        default void saveParked(final long section) {}
    }

    interface Players<P> {

        List<P> online();

        /** 這次存檔開始之後已經存過。 */
        boolean isSaved(P player);

        /**
         * 在玩家所在的區域執行 {@code work}。玩家先離線時改為呼叫 {@code left}，離線時已經存檔。
         *
         * @return false 代表玩家已經離線，兩個都不會呼叫
         */
        boolean run(P player, Runnable work, Runnable left);

        void save(P player);
    }

    private final Players<P> players;
    private final BooleanSupplier closed;
    private final int parallel;
    private final long playerLimit;

    /**
     * @param parallel 同時存檔的區域數。全部的執行緒都在存檔時，其他區域會一起停住
     * @param playerLimit 等待補存玩家的上限（毫秒）。玩家可能停在兩個世界之間，不可以一直等
     */
    SaveSteps(final Players<P> players, final BooleanSupplier closed, final int parallel, final long playerLimit) {
        this.players = players;
        this.closed = closed;
        this.parallel = parallel;
        this.playerLimit = playerLimit;
    }

    /** @return 時間內沒有存到的玩家；關閉伺服器時沒有做完時是 null */
    @Nullable List<P> run(final List<? extends World> worlds) {
        final Semaphore slots = new Semaphore(this.parallel);
        final List<LongSet> allParked = new ArrayList<>(worlds.size());
        for (final World world : worlds) {
            // 等各區域存檔的時候，停放的區塊可能被喚醒：不在下面的清單裡，最後也不再停放。所以要在取得區域之前先記下來
            allParked.add(new LongOpenHashSet(world.parked()));
            final List<LongArrayList> regions = world.regions();
            final Sweep sweep = new Sweep(world, slots, regions);
            for (final LongArrayList sections : regions) {
                if (!this.acquire(slots, 1)) {
                    return null;
                }
                sweep.next(sections.iterator());
            }
        }
        final Semaphore parkedSlots = new Semaphore(PARKED_AT_ONCE);
        for (int index = 0; index < worlds.size(); ++index) {
            final World world = worlds.get(index);
            final LongSet sections = allParked.get(index);
            sections.addAll(world.parked());
            final LongIterator parked = sections.iterator();
            for (int i = 0; i < PARKED_AT_ONCE; ++i) {
                if (!this.acquire(parkedSlots, 1)) {
                    return null;
                }
                nextParked(world, parked, parkedSlots);
            }
        }
        if (!this.acquire(slots, this.parallel) || !this.acquire(parkedSlots, PARKED_AT_ONCE)) { // 全部歸還就代表都存完了
            return null;
        }
        // 途中換到已經存過的區域，或正在兩個區域、兩個世界之間的玩家，上面都不會存到
        final Phaser moving = new Phaser(1);
        final Set<P> missed = ConcurrentHashMap.newKeySet();
        for (final P player : this.players.online()) {
            if (this.players.isSaved(player)) {
                continue;
            }
            missed.add(player);
            moving.register();
            final Runnable left = () -> {
                missed.remove(player);
                moving.arriveAndDeregister();
            };
            if (!this.players.run(player, () -> {
                try {
                    if (!this.players.isSaved(player)) {
                        this.players.save(player);
                    }
                } catch (final RuntimeException ex) {
                    LOGGER.error("無法儲存玩家 {}", player, ex);
                } finally {
                    left.run();
                }
            }, left)) {
                left.run();
            }
        }
        return this.await(moving, this.playerLimit) ? List.copyOf(missed) : null;
    }

    /** 儲存下一個停放的區段。做完一個才接著下一個，同時做的數量不會超過開始時的份數。 */
    private static void nextParked(final World world, final LongIterator parked, final Semaphore slots) {
        final long section;
        synchronized (parked) {
            if (!parked.hasNext()) {
                slots.release();
                return;
            }
            section = parked.nextLong();
        }
        world.run(section, () -> {
            try {
                world.saveParked(section);
            } catch (final RuntimeException ex) {
                LOGGER.error("無法儲存停放的區段 {}", section, ex);
            } finally {
                nextParked(world, parked, slots);
            }
        }, () -> nextParked(world, parked, slots));
    }

    /** @return 關閉伺服器時沒有等到時是 false：區域不會再執行 */
    private boolean acquire(final Semaphore slots, final int count) {
        try {
            while (!slots.tryAcquire(count, 100L, TimeUnit.MILLISECONDS)) {
                if (this.closed.getAsBoolean()) {
                    return false;
                }
            }
            return true;
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean await(final Phaser pending, final long limit) {
        final long start = System.nanoTime();
        final int phase = pending.arrive();
        while (true) {
            try {
                pending.awaitAdvanceInterruptibly(phase, 100L, TimeUnit.MILLISECONDS);
                return true;
            } catch (final TimeoutException ex) {
                if (this.closed.getAsBoolean()) {
                    return false; // 區域不會再執行
                }
                if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= limit) {
                    return true;
                }
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private static final class Sweep {

        private final World world;
        private final Semaphore slots;
        /** 還沒儲存的區段。區域可能在途中合併或分割，所以記的是區段，不是區域。 */
        private final LongOpenHashSet remaining = new LongOpenHashSet();

        private Sweep(final World world, final Semaphore slots, final List<LongArrayList> regions) {
            this.world = world;
            this.slots = slots;
            regions.forEach(this.remaining::addAll);
        }

        /** 每個區域各自往下做。通常第一次就存完整個區域，只有途中分割時才需要再去其他地方。 */
        private void next(final LongIterator sections) {
            while (sections.hasNext()) {
                final long section = sections.nextLong();
                if (!this.isRemaining(section) || !this.world.isLoaded(section)) {
                    continue; // 途中卸載的，卸載時已經存檔
                }
                this.world.run(section, () -> {
                    try {
                        this.save(section);
                    } catch (final RuntimeException ex) {
                        LOGGER.error("無法儲存區段 {} 所在的區域", section, ex);
                    } finally {
                        synchronized (this.remaining) {
                            this.remaining.remove(section); // 失敗時也不重試
                        }
                        this.next(sections);
                    }
                }, () -> this.next(sections));
                return;
            }
            this.slots.release();
        }

        private boolean isRemaining(final long section) {
            synchronized (this.remaining) {
                return this.remaining.contains(section);
            }
        }

        private void save(final long section) {
            synchronized (this.remaining) {
                if (!this.remaining.contains(section)) {
                    return; // 排隊時和已經存過的區域合併
                }
                this.world.current().forEachRemaining((long owned) -> this.remaining.remove(owned));
            }
            this.world.save();
        }
    }
}
