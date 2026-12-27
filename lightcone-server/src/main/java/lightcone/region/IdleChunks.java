package lightcone.region;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import lightcone.config.LightConeConfig;
import lightcone.entity.PlayerMobCaps;
import lightcone.plugin.AsyncReads;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.jspecify.annotations.Nullable;

/**
 * 停放閒置的區塊：已載入、但沒有東西會執行的區塊不計入切區。
 *
 * <p>停放期間內容凍結，任何執行緒都可以在 {@link #tryRead} 與 {@link #endRead} 之間讀取，但沒有人可以修改。
 * 要修改的必須先擁有那個位置，再呼叫 {@link #beforeChange} 讓區塊重新計入切區。
 */
public final class IdleChunks {

    /** 第一次使用時固定下來，必須在讀取設定之後。緩衝要能小於 5 個區塊才有意義，所以跟著 {@code precise-borders}。 */
    public static final boolean ENABLED = CompactRegions.PRECISE_BORDERS && LightConeConfig.get().regions.parkIdleChunks();

    private IdleChunks() {}

    public static boolean isIdle(final LevelChunk chunk) {
        return ENABLED && chunk.lightcone$freeze.isFrozen();
    }

    /** 改變區塊內容之前呼叫，目前的執行緒必須擁有這個位置。 */
    public static void beforeChange(final LevelChunk chunk) {
        if (ENABLED && chunk.lightcone$freeze.isFrozen()) {
            chunk.moonrise$getChunkHolder().lightcone$wake();
        }
    }

    /**
     * 改變生態域之前呼叫。排隊的外掛可以在自己的執行緒修改，允不允許由外掛介面檢查過了。那裡不能喚醒，所以直接改，
     * 改完通知區塊時會請所屬的區域喚醒並重新存檔。
     */
    public static void beforeBiomeChange(final LevelChunk chunk) {
        if (isIdle(chunk) && !AsyncReads.mayApply()) {
            beforeChange(chunk);
        }
    }

    /**
     * 目前的執行緒擁有這個位置時才喚醒，用在不是所有呼叫者都是主人的地方。
     *
     * @return 區塊現在屬於目前的區域，可以修改
     */
    public static boolean wakeIfOwned(final LevelChunk chunk) {
        if (!isIdle(chunk)) {
            return true;
        }
        // 停止伺服器的執行緒對所有位置都算擁有，但沒有區域可以放回去
        if (TickThread.isShutdownThread() || !TickThread.isTickThreadFor(chunk.getLevel(), chunk.getPos())) {
            return false;
        }
        chunk.moonrise$getChunkHolder().lightcone$wake();
        return true;
    }

    /** 用在交出停放的實體之前。 */
    public static void wakeIfOwned(final ServerLevel world, final int chunkX, final int chunkZ) {
        final LevelChunk chunk = ENABLED ? chunkOf(world, chunkX, chunkZ) : null;
        if (chunk != null) {
            wakeIfOwned(chunk);
        }
    }

    public static void beforeChange(final ServerLevel world, final int chunkX, final int chunkZ) {
        final LevelChunk chunk = ENABLED ? chunkOf(world, chunkX, chunkZ) : null;
        if (chunk != null) {
            beforeChange(chunk);
        }
    }

    public static void beforeChange(final ServerLevel world, final BlockPos pos) {
        beforeChange(world, pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** 不屬於目前區域的區塊是否可以讀取。回傳 true 時必須呼叫 {@link #endRead}，中間不可以等待任何東西。 */
    public static boolean tryRead(final LevelChunk chunk) {
        return ENABLED && chunk != null && chunk.lightcone$freeze.tryRead();
    }

    public static void endRead(final LevelChunk chunk) {
        chunk.lightcone$freeze.endRead();
    }

    /** 裡面的實體是否都可以停放，由區塊所屬的區域呼叫。 */
    public static boolean canPark(final ServerLevel world, final ChunkEntitySlices entities) {
        return ParkedEntities.canPark(world, entities);
    }

    /** 由區塊所屬的區域呼叫，區塊本身已經離開區域的清單。 */
    public static void freeze(final LevelChunk chunk, final ChunkEntitySlices entities) {
        final int reach = ParkedEntities.trackReach(entities.getAllEntities());
        chunk.lightcone$trackReach = reach;
        chunk.lightcone$countedMobs = PlayerMobCaps.countedMobs((ServerLevel)chunk.getLevel(), entities.getAllEntities());
        MAX_TRACK_REACH.accumulateAndGet(reach, Math::max);
        final boolean scheduled = ParkedEntities.park(((ServerLevel)chunk.getLevel()).getCurrentWorldData(), entities, chunk.lightcone$freeze);
        chunk.lightcone$freeze.freeze();
        RegionCounters.PARKED.increment();
        if (chunk.persistentDataContainer.lightcone$changed == null) {
            chunk.persistentDataContainer.lightcone$changed = () -> saveAgain(chunk);
        }
        if (scheduled || chunk.lightcone$hasUnsavedContent()) {
            requestWake(chunk);
        }
    }

    /** 停放中的區塊裡，計入生怪上限的生物依種類各有幾隻。任何執行緒都可以呼叫；沒有停放或一隻都沒有時是 null。 */
    public static int @Nullable [] countedMobs(final ServerLevel world, final int chunkX, final int chunkZ) {
        return world.getChunkSource().moonrise$getFullChunkIfLoaded(chunkX, chunkZ) instanceof final LevelChunk chunk && isIdle(chunk) ? chunk.lightcone$countedMobs : null;
    }

    /** 喚醒的最後一步，區塊本身已經回到區域的清單。 */
    public static void restoreEntities(final RegionizedWorldData worldData, final ChunkEntitySlices entities, final long tickOffset, final long redstoneOffset) {
        ParkedEntities.unpark(worldData, entities, tickOffset, redstoneOffset);
    }

    // 停放過的實體最遠會被看到的距離，讓玩家移動時不必檢查更遠的區塊
    private static final AtomicInteger MAX_TRACK_REACH = new AtomicInteger();

    /** 玩家換了區塊之後呼叫：現在看得到的實體，所在的區塊要先回到區域才會開始追蹤。 */
    public static void wakeAround(final ServerLevel world, final int chunkX, final int chunkZ, final int viewDistance) {
        if (!ENABLED) {
            return;
        }
        final int radius = Math.min(viewDistance, MAX_TRACK_REACH.get());
        for (int dz = -radius; dz <= radius; ++dz) {
            for (int dx = -radius; dx <= radius; ++dx) {
                if (world.moonrise$getFullChunkIfLoaded(chunkX + dx, chunkZ + dz) instanceof final LevelChunk chunk && isIdle(chunk)
                    && Math.max(Math.abs(dx), Math.abs(dz)) <= chunk.lightcone$trackReach && !wakeIfOwned(chunk)) {
                    requestWake(chunk);
                }
            }
        }
    }

    /** 由位置的主人呼叫。回來之後不會再有其他執行緒讀取。 */
    public static void thaw(final LevelChunk chunk) {
        chunk.lightcone$freeze.thaw();
        RegionCounters.WOKEN.increment();
    }

    /** 請所屬的區域喚醒，用在目前的執行緒需要擁有區塊、但不能等的地方。 */
    public static void requestWake(final LevelChunk chunk) {
        if (chunk.lightcone$wakeRequested.compareAndSet(false, true)) {
            final ServerLevel world = (ServerLevel)chunk.getLevel();
            world.moonrise$getChunkTaskScheduler().scheduleChunkTaskEventually(chunk.getPos().x(), chunk.getPos().z(), () -> {
                chunk.lightcone$wakeRequested.set(false);
                beforeChange(chunk);
            });
        }
    }

    /**
     * 停放期間不會自動存檔，內容必須一直和硬碟相同。外掛資料這類不必先擁有區塊就能改的內容改變之後，要回到區域重新存檔。
     */
    public static void saveAgain(final LevelChunk chunk) {
        if (isIdle(chunk) && !wakeIfOwned(chunk)) {
            requestWake(chunk);
        }
    }

    /**
     * 外掛改變實體之前呼叫。少數外掛介面不檢查擁有權，外掛也可以留著先前取得的物件，所以停放之後仍然可能被改變。
     *
     * <p>實體沒有「改過沒有」的紀錄。不能當場喚醒時先記下來，喚醒之前就執行的全部存檔才不會漏掉。
     */
    public static void beforeChange(final Entity entity) {
        if (entity.lightcone$parked && entity.level() instanceof final ServerLevel world) {
            final LevelChunk chunk = chunkOf(world, entity.moonrise$getSectionX(), entity.moonrise$getSectionZ());
            if (chunk != null && !wakeIfOwned(chunk)) {
                chunk.lightcone$freeze.markStale();
                requestWake(chunk);
            }
        }
    }

    /** 外掛改變方塊實體之前呼叫，用在不會通知區塊的改變。 */
    public static void beforeChange(final BlockEntity blockEntity) {
        if (ENABLED && blockEntity.getLevel() instanceof final ServerLevel world) {
            final LevelChunk chunk = chunkOf(world, blockEntity.getBlockPos().getX() >> 4, blockEntity.getBlockPos().getZ() >> 4);
            if (chunk != null && isIdle(chunk) && chunk.blockEntities.get(blockEntity.getBlockPos()) == blockEntity) {
                chunk.markUnsaved();
            }
        }
    }

    /** 外掛使用先前取得的物品欄之前呼叫。方塊的物品欄改變時會通知區塊，實體的不會。 */
    public static void beforeChange(final Container container) {
        if (!ENABLED) {
            return;
        }
        if (container instanceof final Entity entity) {
            beforeChange(entity);
        } else if (container instanceof final SimpleContainer simple && simple.getOwner() instanceof final CraftEntity owner) {
            beforeChange(owner.getHandleRaw());
        }
    }

    /** 實體不一定知道自己被改過，外掛可以在自己的執行緒直接寫入欄位，所以有實體就要存。內容相同時不會重寫。 */
    private static boolean mustVisit(final NewChunkHolder holder, final LevelChunk chunk) {
        final ChunkEntitySlices entities = holder.getEntityChunk();
        return chunk.lightcone$hasUnsavedContent() || chunk.lightcone$freeze.owesSave() || chunk.lightcone$freeze.isStale() || entities != null && !entities.isEmpty();
    }

    /** 全部存檔時要處理，而且不屬於任何區域的停放區塊。 */
    public static LongArrayList unsaved(final ServerLevel world) {
        final LongArrayList ret = new LongArrayList();
        if (ENABLED) {
            for (final NewChunkHolder holder : world.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolders()) {
                if (holder.getCurrentChunk() instanceof final LevelChunk chunk && isIdle(chunk) && mustVisit(holder, chunk)
                    && world.regioniser.getRegionAtUnsynchronised(holder.chunkX, holder.chunkZ) == null) {
                    ret.add(CoordinateUtils.getChunkKey(holder.chunkX, holder.chunkZ));
                }
            }
        }
        return ret;
    }

    /** 停放中的實體有工作要執行。任何執行緒都可以呼叫。 */
    public static void requestWake(final Entity entity) {
        if (entity.level() instanceof final ServerLevel world) {
            requestWake(world, entity.moonrise$getSectionX(), entity.moonrise$getSectionZ());
        }
    }

    static void requestWake(final ServerLevel world, final int chunkX, final int chunkZ) {
        final LevelChunk chunk = chunkOf(world, chunkX, chunkZ);
        if (chunk != null) {
            requestWake(chunk);
        }
    }

    /** 實體所在的區塊。剛離開載入範圍、還在等著卸下的也算，它一樣可能停放。 */
    static LevelChunk chunkOf(final ServerLevel world, final int chunkX, final int chunkZ) {
        final NewChunkHolder holder = world.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(chunkX, chunkZ);
        return holder != null && holder.getCurrentChunk() instanceof final LevelChunk chunk ? chunk : null;
    }

    /** 外掛 API 讀取方塊之前的檢查：不屬於目前區域的位置，只有停放中的區塊可以讀。 */
    public static void ensureReadable(final Level world, final BlockPos pos, final String reason) {
        if (!ENABLED || TickThread.isTickThreadFor(world, pos) || !isReadable(world, pos.getX() >> 4, pos.getZ() >> 4)) {
            TickThread.ensureTickThread(world, pos, reason);
        }
    }

    private static boolean isReadable(final Level world, final int chunkX, final int chunkZ) {
        return world instanceof ServerLevel level && isInRegionOf(level)
            && level.moonrise$getFullChunkIfLoaded(chunkX, chunkZ) instanceof LevelChunk chunk && isIdle(chunk);
    }

    /**
     * 位置不屬於目前的區域，但離它不到 2 格。停放的區塊屬於這個區域時，隔壁一樣看得到的區塊可能還不屬於任何區域，所以在
     * 邊緣改方塊會更新到那裡。更新本身要交給 {@link BoundaryUpdates#defer}。
     */
    public static boolean isBesideOwn(final Level world, final BlockPos pos) {
        if (!ENABLED || !(world instanceof final ServerLevel level) || TickThread.isTickThreadFor(level, pos) || !isInRegionOf(level)) {
            return false;
        }
        final int minX = (pos.getX() - 2) >> 4, maxX = (pos.getX() + 2) >> 4;
        final int minZ = (pos.getZ() - 2) >> 4, maxZ = (pos.getZ() + 2) >> 4;
        return TickThread.isTickThreadFor(level, minX, minZ) || TickThread.isTickThreadFor(level, minX, maxZ)
            || TickThread.isTickThreadFor(level, maxX, minZ) || TickThread.isTickThreadFor(level, maxX, maxZ);
    }

    // 其他執行緒照原本的規則拒絕，不會因為區塊剛好停放而有時可以讀
    private static boolean isInRegionOf(final ServerLevel world) {
        final var region = TickRegionScheduler.getCurrentRegion();
        return region != null && region.regioniser.world == world;
    }

    /**
     * 玩家周圍固定計入切區的半徑。會執行的範圍一定要涵蓋；另外，玩家看得到的區塊只要正在被別的區域使用，兩邊就必須已經
     * 合併，這樣不屬於自己又看得到的區塊一定是凍結的。
     */
    public static int holdRadius(final int tickViewDistance, final int loadViewDistance) {
        return Math.max(tickViewDistance + 1, loadViewDistance - 3);
    }

    /** 這個位置有沒有還沒處理的方塊事件。停放之後位置可能不屬於任何區域，事件會遺失。 */
    public static boolean hasBlockEvents(final ServerLevel world, final int chunkX, final int chunkZ) {
        return world.getCurrentWorldData().lightcone$hasBlockEvents(CoordinateUtils.getChunkKey(chunkX, chunkZ));
    }
}
