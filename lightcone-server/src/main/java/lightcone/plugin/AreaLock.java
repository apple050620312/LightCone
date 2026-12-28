package lightcone.plugin;

import ca.spottedleaf.concurrentutil.lock.ReentrantAreaLock;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import com.mojang.logging.LogUtils;
import lightcone.config.LightConeConfig;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CarvedPumpkinBlock;
import net.minecraft.world.level.block.SpongeBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;

/** 區塊系統的區域鎖，另外記住 tick 執行緒目前持有幾把：協調器查不到這種鎖的擁有者，持有時不可以等待別的區域。 */
public final class AreaLock {

    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * 外掛會直接讀 {@code ChunkTaskScheduler.schedulingLockArea}，編譯時記下的型別是 {@link ReentrantAreaLock}。
     *
     * <p>JVM 找欄位時名稱與型別都要相同，子類別裡找不到就往父類別找，所以原本型別的欄位放在這裡，子類別裡同名的是 {@link AreaLock}。
     */
    public abstract static class SchedulingField {

        public ReentrantAreaLock schedulingLockArea;
    }

    /** 和 {@link SchedulingField} 相同，給 {@code ChunkHolderManager.ticketLockArea} 用。 */
    public abstract static class TicketField {

        public ReentrantAreaLock ticketLockArea;
    }

    /**
     * 見 {@link StackRoom}，合計約 64 KB。區塊系統的步驟比較多，第一次執行時還要準備類別，實測最多用到 52 KB。
     *
     * <p>下面每一種都可能包含它前面的那幾種，所以要的一定比前面多：外層確認過，裡面就不會在改到一半時才發現不夠。
     */
    private static final int BLOCK_LEVELS = 2 * StackRoom.LEVELS;
    private static final int TRACK_LEVELS = 64;
    private static final int LOCK_LEVELS = 112;
    private static final int ENTITY_LEVELS = LOCK_LEVELS + StackRoom.LEVELS;
    private static final int REMOVE_LEVELS = ENTITY_LEVELS + StackRoom.LEVELS;
    private static final int TASK_LEVELS = REMOVE_LEVELS + StackRoom.LEVELS;
    static final int LOAD_LEVELS = TASK_LEVELS + StackRoom.LEVELS;
    private static final int MOVE_LEVELS = LOAD_LEVELS + 4 * StackRoom.LEVELS;

    public final int coordinateShift;
    private final ReentrantAreaLock lock;

    public AreaLock(final int coordinateShift) {
        this.coordinateShift = coordinateShift;
        this.lock = new ReentrantAreaLock(coordinateShift);
    }

    /** 外掛直接使用的鎖，和包裝過的是同一把，只是不計數。 */
    public ReentrantAreaLock original() {
        return this.lock;
    }

    /**
     * 外掛無限呼叫自己時，堆疊可能在上鎖、解鎖，或改區塊資料的途中用完，之後整台伺服器都會停住。所以拿第一把鎖之前先確認空間夠做完
     * 整件事，見 {@link StackRoom}。已經持有別把時不再確認：那時可能改到一半，在這裡丟出例外反而會停在一半。
     *
     * <p>不看是不是外掛的程式碼：標示支援區域執行緒的外掛不會登記，看不出來。
     */
    private static void makeRoom(final int levels) {
        if (Thread.currentThread() instanceof TickThread thread && thread.lightcone$plugins.areaLocks == 0
            && LightConeConfig.get().crashProtection.reserveStack()) {
            StackRoom.ensure(levels, ++thread.lightcone$plugins.turns);
        }
    }

    /**
     * 上鎖之前就要先改別的資料時，在那之前呼叫：取出工作、排入工作、更新票券的等級。
     *
     * <p>確認一定要放在整件事開始之前：改到一半才確認的話，堆疊明明還夠也會停在那裡，比不確認更容易壞。
     */
    public static void makeRoom() {
        makeRoom(TASK_LEVELS);
    }

    /**
     * 改方塊之前呼叫。方塊改了之後還要更新清單、排入光照、處理方塊實體。清單改到一半的話，再改同一個位置時會出錯，整台伺服器停止；
     * 光照排不進去的話，方塊改了，其他的卻都沒有做。
     *
     * <p>外掛常一次改幾十萬格，所以只要剛好夠用的空間。排入光照時偶爾會上鎖，見 {@link #beginChecked}。
     */
    public static void makeRoomForBlock(final BlockState old, final BlockState state) {
        if (old != state) {
            makeRoom(old.hasBlockEntity() || state.hasBlockEntity() || addsEntities(state.getBlock()) ? REMOVE_LEVELS : BLOCK_LEVELS); // 方塊實體會掉出內容，每一疊都要登記到世界
        }
    }

    /** 放下的當下就可能加入實體的方塊：通電的 TNT 會點燃，雕刻南瓜會組成傀儡，海綿吸水時海帶與海草會掉落。 */
    private static boolean addsEntities(final Block block) {
        return block instanceof TntBlock || block instanceof CarvedPumpkinBlock || block instanceof SpongeBlock;
    }

    /**
     * 已經改了一部分、途中還要上鎖的事情，在上鎖之前呼叫：到 {@link #endChecked} 為止，上鎖時不照平常的標準確認。開始改之前要先確認過，
     * 這時才因為空間不夠而中斷，反而會停在一半。中間不可以執行外掛，也不可以等別的區域。
     */
    public static void beginChecked() {
        if (Thread.currentThread() instanceof TickThread thread) {
            makeRoom(StackRoom.LEVELS); // 沒有先確認過的呼叫者，至少不要停在鎖的中間
            ++thread.lightcone$plugins.areaLocks;
        }
    }

    /** 和 {@link #beginChecked} 成對，放在 {@code finally}。 */
    public static void endChecked() {
        if (Thread.currentThread() instanceof TickThread thread) {
            --thread.lightcone$plugins.areaLocks;
        }
    }

    /**
     * 區域的 tick 結束時呼叫，這時一定沒有持有任何一把。少減一次的話，這條執行緒之後不再確認堆疊，也永遠不能存取別的區域，卻沒有地方會
     * 發現。
     */
    public static void afterTick() {
        if (Thread.currentThread() instanceof TickThread thread && thread.lightcone$plugins.areaLocks != 0) {
            final int left = thread.lightcone$plugins.areaLocks;
            thread.lightcone$plugins.areaLocks = 0;
            LOGGER.error("區域的 tick 結束時，還記著持有 {} 把區塊的鎖，已經歸零。請回報這個問題", left);
        }
    }

    /** 玩家開始或不再看得到實體之前呼叫。清單改到一半時數量會變成負的，區域下一次讀它時就會出錯。加入實體的途中也會經過這裡，要得比那邊少。 */
    public static void makeRoomToTrack() {
        makeRoom(TRACK_LEVELS);
    }

    /** 把實體登記到世界之前呼叫。 */
    public static void makeRoomForEntity() {
        makeRoom(ENTITY_LEVELS);
    }

    /**
     * 寫入實體的座標之前呼叫：會換到另一個區塊時先確認。換區塊時先從舊的拿掉、再放進新的，停在中間的話實體不屬於任何區塊，區域下
     * 一次追蹤它時就會出錯，整台伺服器停止。寫入座標之後才確認也不行：不再移動的實體會一直登記在舊的區塊。
     */
    public static void makeRoomToCross(final Entity entity, final double x, final double y, final double z) {
        if (isCrossing(entity, (ChunkSystemEntity)entity, x, y, z)) {
            makeRoom(ENTITY_LEVELS);
        }
    }

    /** 判斷的方式和實體查找換區塊時相同。 */
    private static boolean isCrossing(final Entity entity, final ChunkSystemEntity registered, final double x, final double y, final double z) {
        if (registered.moonrise$getChunkStatus() == null) {
            return false; // 沒有登記在世界裡
        }
        if (Mth.floor(x) >> 4 != registered.moonrise$getSectionX() || Mth.floor(z) >> 4 != registered.moonrise$getSectionZ()) {
            return true;
        }
        final int section = Mth.floor(y) >> 4;
        final int known = registered.moonrise$getSectionY(); // 超出世界高度時登記在最高或最低的那一段
        return section != known && Mth.clamp(section, WorldUtil.getMinSection(entity.level()), WorldUtil.getMaxSection(entity.level())) != known;
    }

    /** 把實體移出世界之前呼叫。移除時可能關掉正在看的物品欄、掉出游標上的物品，所以比加入多。 */
    public static void makeRoomToRemove() {
        makeRoom(REMOVE_LEVELS);
    }

    /** 連續加入或移除好幾個實體之前呼叫：分裂、變身、帶著乘客的載具，以及移除時掉出內容。要的比裡面每一個都多，才不會只做完前幾個。 */
    public static void makeRoomForSeveral() {
        makeRoom(TASK_LEVELS);
    }

    /** 開始載入區塊之前呼叫。登記票券、更新等級與排入工作是分開的步驟，只做完前面的話區塊會一直留著。 */
    public static void makeRoomToLoad() {
        makeRoom(LOAD_LEVELS);
    }

    /** 把實體移出世界、之後才放到別處的事情，在移出之前呼叫。停在中間的話，實體既不在原地也不在目的地。 */
    public static void makeRoomToMove() {
        makeRoom(MOVE_LEVELS);
    }

    private static ReentrantAreaLock.Node locked(final ReentrantAreaLock.Node node) {
        if (Thread.currentThread() instanceof TickThread thread) {
            ++thread.lightcone$plugins.areaLocks;
        }
        return node;
    }

    public ReentrantAreaLock.Node lock(final int x, final int z) {
        makeRoom(LOCK_LEVELS);
        return locked(this.lock.lock(x, z));
    }

    public ReentrantAreaLock.Node lock(final int centerX, final int centerZ, final int radius) {
        makeRoom(LOCK_LEVELS);
        return locked(this.lock.lock(centerX, centerZ, radius));
    }

    public ReentrantAreaLock.Node lock(final int fromX, final int fromZ, final int toX, final int toZ) {
        makeRoom(LOCK_LEVELS);
        return locked(this.lock.lock(fromX, fromZ, toX, toZ));
    }

    public void unlock(final ReentrantAreaLock.Node node) {
        try {
            this.lock.unlock(node);
        } finally {
            if (Thread.currentThread() instanceof TickThread thread) {
                --thread.lightcone$plugins.areaLocks; // 少減一次的話，這條執行緒之後永遠不能存取別的區域
            }
        }
    }

    public boolean isHeldByCurrentThread(final int x, final int z) {
        return this.lock.isHeldByCurrentThread(x, z);
    }

    public boolean isHeldByCurrentThread(final int centerX, final int centerZ, final int radius) {
        return this.lock.isHeldByCurrentThread(centerX, centerZ, radius);
    }

    public boolean isHeldByCurrentThread(final int fromX, final int fromZ, final int toX, final int toZ) {
        return this.lock.isHeldByCurrentThread(fromX, fromZ, toX, toZ);
    }
}
