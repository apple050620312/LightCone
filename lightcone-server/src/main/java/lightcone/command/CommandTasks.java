package lightcone.command;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.commands.FeedbackForwardingSender;
import io.papermc.paper.threadedregions.RegionizedServer;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import lightcone.plugin.CrossRegionConflictException;
import lightcone.plugin.ExclusiveCommands;
import lightcone.plugin.RegionAccess;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.jspecify.annotations.Nullable;

/**
 * 原版指令的工作排程。對象在目前區域或獨占期間立刻執行，
 * 結果與錯誤透過 {@link CommandRun} 回到指令本身，{@code execute store}、函式與後面的指令才會看到正確的數值。
 */
public final class CommandTasks {

    /** 交給別的區域、還沒做的。對象一律停下來等指令做完時不會有。 */
    private static final SentWork SENT = new SentWork();
    private static final SentWork.Place GLOBAL = SentWork.Place.of(CommandTasks.class);

    private CommandTasks() {}

    /** 相同時，指令要依輸入順序生效。外掛為了讀取輸出，可能每下一個指令就建立一個傳送者，一律當成主控台。 */
    public static Object issuer(final CommandSourceStack source) {
        return source.getBukkitSender() instanceof FeedbackForwardingSender ? source.getServer() : source.source;
    }

    /** 在獨占下執行指令之前呼叫：先做完同一個來源交出去的，指令才會依輸入順序生效。 */
    public static void finishSent(final CommandSourceStack source) {
        SENT.finish(issuer(source));
    }

    /** 世界卸載之後呼叫：還沒做的不會再輪到。 */
    public static void forget(final ServerLevel level) {
        SENT.forget(owner -> owner == level || owner instanceof final CraftEntity entity && entity.getHandleRaw().level() == level);
    }

    /** 前面還有要先等區塊的，而且會動到同一個地方。獨占時已經先做完了。 */
    private static boolean mustFollow(final CommandSourceStack source, final SentWork.Place place) {
        return !ExclusiveCommands.isHeld() && SENT.mustFollow(issuer(source), place);
    }

    /** @return 可以立刻存取這個實體，照單一主執行緒的寫法執行 */
    public static boolean sync(final Entity entity) {
        if (!ExclusiveCommands.isHeld()) {
            return ExclusiveCommands.isEnabled() && TickThread.isTickThreadFor(entity);
        }
        RegionAccess.beforeEntity(WorldEdits.arrive(entity));
        return true;
    }

    /** 給排程入口使用：對方做到一半、現在不能存取時回傳 false，改成一般的排程。 */
    public static boolean trySync(final Entity entity) {
        try {
            return sync(entity);
        } catch (final CrossRegionConflictException ex) {
            return false;
        }
    }

    /** @return 可以立刻存取這個區塊；獨占期間會換到它所在的區域 */
    public static boolean sync(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (!ExclusiveCommands.isHeld()) {
            return ExclusiveCommands.isEnabled() && TickThread.isTickThreadFor(level, chunkX, chunkZ);
        }
        RegionAccess.claim(level, chunkX, chunkZ);
        return true;
    }

    public static boolean syncAll(final Collection<? extends Entity> entities) {
        if (ExclusiveCommands.isHeld()) {
            return true;
        }
        for (final Entity entity : entities) {
            if (!sync(entity)) {
                return false;
            }
        }
        return ExclusiveCommands.isEnabled();
    }

    /**
     * 對象可以立刻存取時當場執行，否則交給它所在的區域，不等它做完。
     *
     * @return 對象已經離開世界時是 false，兩個都不會執行
     */
    @SuppressWarnings("unchecked")
    public static <T extends Entity> boolean entity(
        final CommandSourceStack source, final T entity, final Consumer<? extends Entity> run, final @Nullable Consumer<T> retired
    ) {
        if (sync(entity)) {
            ((Consumer<Entity>)run).accept(entity);
            return true;
        }
        return schedule(source, entity.getBukkitEntity(), (Consumer<Entity>)run, (Consumer<Entity>)retired);
    }

    /** 對象可以立刻存取時當場執行，否則交給它所在的區域；對方做到一半時也是。沒有啟用獨占時和 Folia 相同。 */
    @SuppressWarnings("unchecked")
    public static void send(final CommandSourceStack source, final Entity entity, final Consumer<? extends Entity> run) {
        final CraftEntity target = entity.getBukkitEntity();
        if (!ExclusiveCommands.isEnabled() || trySync(target.getHandleRaw())) {
            target.taskScheduler.scheduleOrExecute(run);
        } else {
            schedule(source, target, (Consumer<Entity>)run, null);
        }
    }

    /** 和 {@link #send} 相同，但對象在目前區域時也隔一個 tick 才執行。 */
    @SuppressWarnings("unchecked")
    public static void sendLater(final CommandSourceStack source, final Entity entity, final Consumer<? extends Entity> run) {
        schedule(source, entity.getBukkitEntity(), (Consumer<Entity>)run, null);
    }

    private static boolean schedule(
        final CommandSourceStack source, final CraftEntity target, final Consumer<Entity> run, final @Nullable Consumer<Entity> retired
    ) {
        final SentWork.Step step = SENT.add(
            issuer(source), SentWork.Place.of(target), () -> !target.taskScheduler.isRetiredOffThread() && sync(target.getHandleRaw()),
            () -> run.accept(target.getHandleRaw()));
        final boolean scheduled = target.taskScheduler.schedule((final Entity now) -> step.run(() -> run.accept(now)), (final Entity now) -> {
            if (step.drop() && retired != null) {
                retired.accept(now);
            }
        }, 1L);
        if (!scheduled) {
            step.drop();
        }
        return scheduled;
    }

    public static void global(final CommandSourceStack source, final Runnable run) {
        if (ExclusiveCommands.isHeld() || ExclusiveCommands.isEnabled() && RegionizedServer.isGlobalTickThread()) {
            run.run();
        } else {
            RegionizedServer.getInstance().addTask(SENT.add(issuer(source), GLOBAL, ExclusiveCommands::isHeld, run));
        }
    }

    public static void region(final CommandSourceStack source, final ServerLevel level, final int chunkX, final int chunkZ, final Runnable run) {
        final SentWork.Place place = new SentWork.Place(level, chunkX, chunkX, chunkZ, chunkZ, false);
        if (!mustFollow(source, place) && sync(level, chunkX, chunkZ)) {
            run.run();
        } else {
            final SentWork.Step step = SENT.add(issuer(source), place, () -> sync(level, chunkX, chunkZ), run);
            SENT.start(step, () -> RegionizedServer.getInstance().taskQueue.queueOrExecuteTickTask(level, chunkX, chunkZ, step));
        }
    }

    /**
     * 先載入範圍內的區塊再執行；對象都在目前區域或獨占期間不需要，存取時才同步載入。
     *
     * @param pos 範圍的中心
     * @param radius 往外幾格
     */
    public static void loadChunks(
        final CommandSourceStack source, final ServerLevel level, final BlockPos pos, final int radius, final ChunkStatus status,
        final Priority priority, final Consumer<List<ChunkAccess>> run
    ) {
        loadChunks(
            source, level, pos.getX() - radius >> 4, pos.getX() + radius >> 4, pos.getZ() - radius >> 4, pos.getZ() + radius >> 4, status, priority, run);
    }

    public static void loadChunks(
        final CommandSourceStack source, final ServerLevel level, final int minX, final int maxX, final int minZ, final int maxZ,
        final ChunkStatus status, final Priority priority, final Consumer<List<ChunkAccess>> run
    ) {
        final SentWork.Place place = new SentWork.Place(level, minX, maxX, minZ, maxZ, true);
        if (!mustFollow(source, place) && canLoad(level, minX, maxX, minZ, maxZ)) {
            run.accept(List.of());
        } else {
            final SentWork.Step step = SENT.add(
                issuer(source), place, () -> ExclusiveCommands.isHeld() && RegionAccess.claim(level, minX, minZ, maxX, maxZ),
                () -> run.accept(List.of()));
            SENT.start(step, () -> level.moonrise$loadChunksAsync(
                minX, maxX, minZ, maxZ, status, priority, chunks -> step.run(() -> run.accept(chunks))));
        }
    }

    private static boolean canLoad(final ServerLevel level, final int minX, final int maxX, final int minZ, final int maxZ) {
        return ExclusiveCommands.isHeld() || ExclusiveCommands.isEnabled() && TickThread.isTickThreadFor(level, minX, minZ, maxX, maxZ);
    }
}
