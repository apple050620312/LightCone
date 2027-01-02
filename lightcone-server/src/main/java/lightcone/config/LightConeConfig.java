package lightcone.config;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import lightcone.compat.CanvasOptions;
import lightcone.compat.CanvasSettings;
import lightcone.cpu.CpuAffinity;
import lightcone.memory.HeapAdvice;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * {@code config/lightcone.yml}。啟動時讀一次，改完要重新啟動。
 *
 * <p>每項功能都能單獨關閉，關閉後的行為和 Folia 相同。
 */
public final class LightConeConfig {

    private static final Logger LOGGER = LogUtils.getLogger();
    /** 和設定檔放在同一個資料夾，見 {@link #leaveMark}。 */
    private static final String MARKER = ".lightcone";
    /** 記號裡的這一行代表伺服器原本使用 Folia。 */
    private static final String FROM_FOLIA = "came-from-folia: true";

    /**
     * 區域切分。
     *
     * @param compact 只有完整載入的區塊才計入切區
     * @param sectionExponent section 邊長是 2 的幾次方個區塊
     * @param bufferSections 完整載入的範圍外，保留幾個 section 當緩衝
     * @param mergeRadius 兩個區域的 section 相距多少以內要合併
     * @param releaseDelayTicks 區塊離開範圍後，等多久才卸下並移出切區
     * @param preciseBorders 區域邊界只看實際的歸屬，緩衝才能小於 5 個區塊
     * @param earlySplit 分割只看合併半徑
     * @param skipFailedTasks 核心排定的工作碰到別的區域時只放棄那一件
     * @param earlyChunkTasks 外掛在等區塊載入時，在 tick 之間就執行那個區域的區塊工作
     * @param waitForChunks 動作範圍超出目前的區域時，先載入整個範圍再執行
     * @param parkIdleChunks 外圈沒有東西會動的區塊不計入切區
     * @param parkDelayTicks 停放之前要等多久
     * @param tasksBetweenTicks 玩家的操作與區域的工作不等下一個 tick
     * @param spreadTicks 把各區域執行 tick 的時間錯開
     */
    public record Regions(boolean compact, int sectionExponent, int bufferSections, int mergeRadius, int releaseDelayTicks,
                          boolean preciseBorders, boolean earlySplit, boolean skipFailedTasks, boolean earlyChunkTasks, boolean waitForChunks,
                          boolean parkIdleChunks, int parkDelayTicks, boolean tasksBetweenTicks, boolean spreadTicks) {}

    /**
     * 外掛相容層。
     *
     * @param allowUnsupported 允許載入沒有標示支援區域執行緒的外掛，以排隊方式執行
     * @param nativePlugins 不論有沒有標示，都當成支援區域執行緒
     * @param queuedPlugins 不論有沒有標示，都以排隊方式執行
     * @param queueKnown 標示支援區域執行緒、但已知直接執行會少做事或出錯的外掛，也以排隊方式執行
     * @param slowWarningMillis 單次占用超過多久就記錄警告
     * @param partialSearches 標示支援的外掛查詢實體時，範圍碰到別的區域也照常查詢，結果不包含那裡的實體
     * @param sharedMainThread 排隊的外掛一律看到同一條主執行緒，{@code ThreadLocal} 也共用
     * @param legacyScheduler 標示支援區域執行緒的外掛也可以使用 {@code BukkitScheduler}
     * @param directCalls 排隊的外掛直接呼叫伺服器核心的方法時，先換到那個位置的區域
     * @param suggestQueued 標示支援區域執行緒的外掛在錯誤的執行緒存取世界時，建議加進排隊名單
     * @param borrowRegions 標示支援區域執行緒的外掛在錯誤的執行緒存取世界時，暫時停住其他區域讓它做完
     * @param paperTeleports 排隊的外掛傳送對象時，騎乘、乘客與離線的處理和 Paper 相同
     * @param paperOwnership 排隊的外掛詢問某個位置或實體歸不歸目前的執行緒管時，和 Paper 的主執行緒一樣都回答是
     * @param stoppingAccess 關閉伺服器時停用的外掛可以存取所有區域與全域的資料，要求下一個 tick 執行的工作當場做完
     * @param asyncAccess 排隊的外掛可以在自己的執行緒上讀寫
     * @param adaptiveQueue 主機很忙、執行緒醒得慢時，延後指定下一個輪到誰
     * @param foliaBrand 外掛查詢品牌相容時承認 Folia
     * @param worldMetadata 任何執行緒都可以存取世界的 metadata
     * @param defaultPermissions 預設為 true 的權限也登記給一般玩家
     * @param blockEntityCount 可以查詢會執行的方塊實體數量
     * @param ownedChunkCallbacks 在別的執行緒要區塊時，接在後面的動作在擁有區塊的執行緒執行
     * @param syncTaskLimitMillis 所有外掛每 tick 的同步工作合計最多做幾毫秒，其餘延後；0 代表不限制
     * @param regionTurns 停住所有區域之後，先讓每個區域各走完一個 tick，才開始下一個全域 tick
     * @param canvasApi 提供 Canvas 的外掛 API，並承認 {@code canvas-supported} 標示
     * @param blockStateSnapshots {@code Block.getState()} 給方塊實體的副本，不是本體
     * @param yieldWhileWaiting 標示支援區域執行緒的外掛停下來等別人做完一件事時，讓別人先走
     * @param mergeRecipeUpdates 外掛連續加入或移除配方時，整理與重送合併成一次，同時別的區域照樣可以查詢
     * @param scoreboardApi 外掛可以建立計分板、目標與隊伍，並替玩家換計分板
     * @param serverWideTps 不在任何區域時也能查詢 TPS 與 tick 耗時，並提供 {@code /mspt}
     */
    public record Plugins(boolean allowUnsupported, Set<String> nativePlugins, Set<String> queuedPlugins, boolean queueKnown, int slowWarningMillis, boolean partialSearches,
                          boolean sharedMainThread, boolean legacyScheduler, boolean directCalls, boolean suggestQueued, boolean borrowRegions, boolean paperTeleports, boolean paperOwnership, boolean stoppingAccess,
                          boolean asyncAccess, boolean adaptiveQueue,
                          boolean foliaBrand, boolean worldMetadata, boolean defaultPermissions, boolean blockEntityCount, boolean ownedChunkCallbacks, int syncTaskLimitMillis, boolean regionTurns, boolean canvasApi, boolean blockStateSnapshots,
                          boolean yieldWhileWaiting, boolean mergeRecipeUpdates, boolean scoreboardApi, boolean serverWideTps) {}

    /**
     * 單一區域內的平行計算。
     *
     * @param enabled 總開關
     * @param maxHelpers 輔助執行緒上限；-1 代表依核心數決定
     * @param entityTracker 平行計算實體追蹤
     * @param pathfinding 平行預先計算地面生物的尋路
     */
    public record Parallel(boolean enabled, int maxHelpers, boolean entityTracker, boolean pathfinding) {}

    /**
     * 移動中的實體跨過區域邊界。
     *
     * @param enabled 關閉時與 Folia 相同：高速移動會停在邊界
     * @param chunkLoadsPerEntity 一個實體每個 tick 最多要求載入幾個區塊
     * @param chunkLoadsPerWorld 一個世界每個 tick 最多為移動中的實體載入幾個區塊
     * @param maxChunksPerMove 投射物一個 tick 內最多前進幾個區塊，其餘留到下一個 tick
     */
    public record Handoff(boolean enabled, int chunkLoadsPerEntity, int chunkLoadsPerWorld, int maxChunksPerMove) {}

    /**
     * 世界管理。
     *
     * @param runtimeChanges 外掛可以在伺服器執行中建立與卸載世界
     * @param stopToCreate 標示支援的外掛建立世界時也停住所有區域
     */
    public record Worlds(boolean runtimeChanges, boolean stopToCreate) {}

    /**
     * 省記憶體。遊戲行為與存檔內容不受影響。
     *
     * @param sharedAdvancements 進度的觸發條件由所有玩家共用，沒有顯示資訊的進度需要時才建立
     * @param compactSections 只有少數幾種方塊的 section 不建立用不到的對照表
     * @param lazyRandomTickIndex 第一次有隨機更新的方塊時才建立索引
     * @param skipUnreadRanges 不登記沒有讀取者的玩家範圍
     * @param trackOfflinePlayers 記錄離線後仍留在記憶體裡的玩家
     * @param lazyContainers 第一次有人用到箱子、木桶、界伏盒時才解析裡面的物品
     * @param releaseRetiredTasks 實體消失後放掉排在它身上、不會再執行的工作
     * @param releaseClientBorders 玩家離開後，外掛給他看的世界邊界不再記著他
     */
    public record Memory(boolean sharedAdvancements, boolean compactSections, boolean lazyRandomTickIndex, boolean skipUnreadRanges, boolean trackOfflinePlayers, boolean lazyContainers, boolean releaseRetiredTasks, boolean releaseClientBorders, boolean heapAdvice) {}

    /**
     * 少做白工。每一項的結果都和原版相同。
     *
     * @param mobCounts 計算自然生成的數量時，只有可能有生成成本的種類才查所在的生態域
     * @param biomeLookup 查生態域時直接使用已經完整載入的區塊
     * @param blockEffects 實體碰到的方塊沒有任何效果時不整理清單
     * @param textConversion 外掛的文字和原版文字互相轉換時，常見的內容直接對應
     * @param harmlessBlocks 實體經過的方塊全部不會影響實體時，不逐格檢查
     * @param healthLookup 生物自己記住目前的生命值
     * @param dataLookup 外掛存在實體、區塊等物件上的資料，沒有的鍵不必查表
     * @param entityLists 外掛列出整個世界的實體之前，先把要看的欄位各讀一次
     */
    public record Performance(boolean mobCounts, boolean biomeLookup, boolean blockEffects, boolean textConversion, boolean harmlessBlocks, boolean healthLookup, boolean dataLookup, boolean entityLists) {}

    /**
     * 傳送。
     *
     * @param keepScreens 傳送到同一個世界的其他區域時，玩家開著的畫面照原版保留
     * @param paperRespawn 死亡後重生時重設的狀態與觸發的事件和 Paper 相同
     * @param loadingScreen 傳送到遠處或別的世界時，一離開原地就顯示載入畫面
     * @param keepVelocity 外掛用 {@code teleportAsync} 傳送並要求保留速度時照做
     * @param alignShulkers 界伏蚌傳送到別的世界時對齊方塊
     * @param afterEvents 標示支援的外掛在事件裡傳走玩家以外的實體時，等這個動作做完再傳送
     * @param removeFarHooks 浮標勾到的對象傳送到同一個世界的其他區域時，浮標消失
     * @param recordNetherEntry 不經過傳送門進入地獄時，也記下進入的位置
     */
    public record Travel(boolean keepScreens, boolean paperRespawn, boolean loadingScreen, boolean keepVelocity, boolean alignShulkers, boolean afterEvents, boolean removeFarHooks, boolean recordNetherEntry) {}

    /**
     * 大量生物時的重複計算。結果都和關閉時相同，{@code targetSearch} 的例外見設定說明。
     *
     * @param sectionBoxes 範圍查詢先用連續陣列排除碰不到的實體
     * @param sensorSort 感測附近生物時，每個實體只算一次距離
     * @param targetSearch 找攻擊目標時，只對可能改變結果的對象檢查視線
     * @param brainSteps 先用記憶的有無排除不可能開始的行為
     * @param poiSearch 搜尋床、工作站、鐘時使用固定範圍的表
     */
    public record Entities(boolean sectionBoxes, boolean sensorSort, boolean targetSearch, boolean brainSteps, boolean poiSearch) {}

    /**
     * 時間。
     *
     * @param clocksCatchUp 日夜時鐘和遊戲時間補上相同的刻數
     */
    public record Time(boolean clocksCatchUp) {}

    /**
     * 計分板。
     *
     * @param teamEffects 隊伍影響友傷、碰撞、發光與名稱顏色，登入時送出整份計分板
     */
    public record Scoreboards(boolean teamEffects) {}

    /**
     * 指令。
     *
     * @param keepRotation 傳送指令沒有指定方向時保留原本的方向
     * @param restart 重新啟動的指令，全部存檔後才結束程序
     * @param blockAndProxiedSenders 所有外掛都可以用方塊與代理發送者執行指令
     * @param commandBlocks 指令方塊與指令方塊礦車會執行指令
     * @param functions 資料包可以自己執行函式
     * @param extraCommands 提供 Folia 停用的管理指令
     * @param waitForTargets 對象在別的區域時，停住所有區域當場做完；否則交給對象所在的區域執行，見 {@link lightcone.command.CommandTargets}
     */
    public record Commands(boolean keepRotation, boolean restart, boolean blockAndProxiedSenders, boolean commandBlocks, boolean functions, boolean extraCommands, boolean waitForTargets) {}

    /**
     * 避免整台伺服器停止的修正。
     *
     * @param playersMovedWhileTracked 走訪附近玩家時，清單可以變短
     * @param playersLeavingWhileTracked 追蹤事件把玩家或實體移走時，不再送出生成封包
     * @param misplacedEntities 把座標不屬於所在區域的實體拉回登記的區塊
     * @param delayTeleports 實體正在加入或移出區塊時，等這次操作做完再傳送
     * @param verifyArrivals 抵達時核對座標與載具，玩家離開後才發生的錯誤只記錄
     * @param rejectForeignMoves 不屬於目前執行緒的實體不可以被改位置，見 {@link lightcone.region.ForeignMoves}
     * @param finishRegionChanges 區域合併與分割時碰到錯誤仍要做完，見 {@link lightcone.region.RegionBookkeeping}
     * @param keepCoreParts 外掛換掉伺服器的排程器時，核心仍用自己的，見 {@link lightcone.plugin.CoreParts}
     * @param prepareClasses 啟動時先初始化出錯時才會用到的類別，見 {@link lightcone.plugin.ReadyClasses}
     * @param stopEndlessEvents 事件一直觸發下一個事件時，在堆疊用完之前就不再通知外掛，見 {@link lightcone.plugin.NestedEvents}
     * @param finishDisconnects 玩家離線、切換到設定階段或關閉伺服器時，其中一步失敗仍做完其他步驟
     * @param redoTeleportConfirmations 確認傳送時目的地已經屬於別的區域，就再傳送一次，不踢出玩家
     * @param reserveStack 動到區塊系統或把實體移出世界之前，先確認堆疊還夠做完，見 {@link lightcone.plugin.AreaLock}
     */
    public record CrashProtection(boolean playersMovedWhileTracked, boolean playersLeavingWhileTracked, boolean misplacedEntities,
                                  boolean delayTeleports, boolean verifyArrivals, boolean rejectForeignMoves,
                                  boolean finishRegionChanges, boolean keepCoreParts, boolean prepareClasses,
                                  boolean stopEndlessEvents, boolean reserveStack, boolean finishDisconnects,
                                  boolean redoTeleportConfirmations) {}

    /**
     * 存檔。
     *
     * @param autosaveSharedData 定期儲存整個世界共用的資料
     * @param protectSharedData 讀不出來的共用資料先備份再寫入，寫入失敗時下次再試
     * @param protectPlayerData 玩家資料讀不出來時拒絕登入，進度與統計先備份再寫入
     * @param protectChunkData 讀不出來的區塊、實體與興趣點不寫回硬碟，見 {@link lightcone.world.LoadFailures}
     * @param loadWithoutLock 讀取共用資料時不持有快取的鎖
     * @param fastShutdown 關閉伺服器時用全部的核心壓縮區塊，並同時等待全部的檔案寫入硬碟
     * @param playersFirst 關閉伺服器時先存玩家再存區塊
     * @param backgroundPlayerData 玩家離線或自動存檔時在背景寫入玩家的檔案，見 {@link lightcone.world.PlayerWrites}
     */
    public record Saving(boolean autosaveSharedData, boolean protectSharedData, boolean protectPlayerData, boolean protectChunkData, boolean loadWithoutLock,
                         boolean fastShutdown, boolean playersFirst, boolean saveAllByRegion, boolean backgroundPlayerData) {}

    /**
     * 執行區域的執行緒。
     *
     * @param useMoreCores 沒有指定執行緒數時，用四分之三的核心執行區域
     * @param honorCatchupTicks {@code misc.catchup-ticks} 有作用
     */
    public record Threads(boolean useMoreCores, boolean honorCatchupTicks) {}

    /**
     * 連線。
     *
     * @param honorPlayerShuffle {@code settings.player-shuffle} 有作用
     * @param joinsPerTick {@code misc.max-joins-per-tick} 是每 tick 的人數，不是同時登入中的人數
     * @param joinPosition 剛進服時從伺服器放玩家的位置開始檢查移動
     * @param vanillaPlayerLimit {@code max-players} 只算進入世界的玩家，每位算一次
     */
    public record Connections(boolean honorPlayerShuffle, boolean joinsPerTick, boolean joinPosition, boolean vanillaPlayerLimit) {}

    /**
     * 和用戶端之間的封包。
     *
     * @param lenientKeepalive 連線確認的回應順序不對、重複或晚到時不斷線
     * @param filterVelocity 只送用戶端用得到的速度封包
     */
    public record Network(boolean lenientKeepalive, boolean filterVelocity) {}

    /**
     * Folia 不會觸發的事件。
     *
     * @param nativePlugins 標示支援區域執行緒的外掛也收得到，不是只有排隊執行的外掛
     * @param checkUnheard 在錯誤的執行緒觸發沒有人監聽的事件時也丟出例外
     */
    public record Events(boolean preLogin, boolean spawnLocation, boolean conversations, boolean syncChat, boolean nativePlugins, boolean checkUnheard) {}

    /**
     * 伺服器管理協定。
     *
     * @param runRequests 在全域區域執行請求
     */
    public record ManagementServer(boolean runRequests) {}

    /**
     * 從其他伺服器換過來。
     *
     * @param canvasConfig 沒有明確設定的項目照 CanvasMC 的設定檔
     * @param canvasData 保留 CanvasMC 存在世界資料夾裡的資料
     * @param fromCanvas 有 CanvasMC 的設定檔，是從 CanvasMC 換過來的伺服器
     */
    public record Compat(boolean canvasConfig, boolean canvasData, boolean fromCanvas) {

        /** 關閉某個項目時照 CanvasMC 的做法，不是照 Folia。兩者不同的地方才需要問。 */
        public boolean likeCanvas() {
            return this.canvasConfig && this.fromCanvas;
        }
    }

    /**
     * 處理器。
     *
     * @param regionPlacement 重的區域固定在不同的執行緒
     * @param affinity 區域執行緒可以使用哪些核心
     */
    public record Cpu(boolean regionPlacement, CpuAffinity.Mode affinity) {

        /** 有任何一項需要各執行緒的 CPU 時間。都關閉時不登記，也不統計。 */
        public boolean measuresThreads() {
            return this.regionPlacement || this.affinity != CpuAffinity.Mode.OFF;
        }
    }

    private static final String WORLDS = "world-settings";

    private static volatile LightConeConfig instance = new LightConeConfig(new YamlConfiguration(), null);
    /** 外掛每次讀取方塊都會用到，所以另外放一份。 */
    private static boolean blockStateSnapshots = instance.plugins.blockStateSnapshots();

    public final Regions regions;
    public final Compat compat;
    public final Plugins plugins;
    public final Parallel parallel;
    public final Handoff handoff;
    public final Worlds worlds;
    public final Memory memory;
    public final Performance performance;
    public final Travel travel;
    public final Entities entities;
    public final Time time;
    public final Commands commands;
    public final Scoreboards scoreboards;
    public final CrashProtection crashProtection;
    public final Saving saving;
    public final Threads threads;
    public final Connections connections;
    public final Network network;
    public final Events events;
    public final ManagementServer managementServer;
    public final Cpu cpu;
    private final YamlConfiguration yaml; // 讀完就不再修改，執行中建立的世界也從這裡讀

    /** @param canvasFile CanvasMC 的設定檔；null 代表不讀 */
    private LightConeConfig(final YamlConfiguration yaml, final @Nullable Path canvasFile) {
        this.yaml = yaml;
        this.compat = new Compat(
            bool(yaml, "compat.canvas-config", true, "資料夾裡有 CanvasMC 的 config/canvas-server.yml 時，這裡設為 auto 的項目照它的設定，從 CanvasMC 換過來的外掛才會和原本一樣運作。只讀取，不會改動那個檔案。換過來會少掉的功能會在啟動時逐項列在主控台；木桶或終界箱設成超過 3 列時會停止啟動，避免多出來的物品消失。關閉時完全不看。"),
            bool(yaml, "compat.canvas-data", true, "從 CanvasMC 換過來時，保留它存在世界資料夾裡的資料，換回去時才讀得到。離線玩家還在飛的終界珍珠會在登入時讀進來，之後和原版一樣存在玩家的存檔；每個世界的視距與模擬距離會照著用，並原樣留著；spigot.yml 有指定數字的世界照 spigot.yml。關閉時不讀也不寫這些資料，換回 CanvasMC 時，每個世界的出生點與難度會被它重設。"),
            canvasFile != null && Files.exists(canvasFile)
        );
        final CanvasSettings canvas = this.compat.canvasConfig() && canvasFile != null ? CanvasSettings.open(canvasFile) : CanvasSettings.NONE;
        final boolean announce = canvasFile != null; // 還沒讀檔時不說
        CanvasOptions.checkContainers(canvas, "config/lightcone.yml"); // 還沒有寫入任何檔案
        canvas.warnIfBroken();
        if (this.compat.canvasConfig() && this.compat.fromCanvas()) {
            final CanvasSettings worlds = CanvasSettings.read(canvasFile.resolveSibling(CanvasOptions.WORLDS_FILE_NAME));
            if (canvas.present() || worlds.present()) { // 其中一個壞掉時，另一個照樣說明
                CanvasOptions.describe(canvas, worlds).forEach(LOGGER::info);
            }
        }
        final CanvasDefaults auto = new CanvasDefaults(yaml, this.compat.likeCanvas());
        this.regions = new Regions(
            auto.read("regions.compact", "true 是只有完整載入的區塊才影響區域大小，區域比較小，玩家比較不會擠在同一個區域。false 與 Folia 相同。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同：外掛直接讀寫幾百格外的位置時，那裡在原本的大小裡仍屬於同一個區域，縮小之後可能就不是了。"),
            integer(yaml, "regions.section-exponent", 1, 0, 8, "section 邊長是 2 的幾次方個區塊。"),
            integer(yaml, "regions.buffer-sections", 1, 1, 16, "完整載入的範圍外，保留幾個 section 當緩衝。越小越容易分開。換算後不到 2 個區塊時會自動提高；precise-borders 關閉時是 5 個區塊。"),
            integer(yaml, "regions.merge-radius", 1, 1, 16, "兩個區域的 section 相距多少以內要合併。"),
            integer(yaml, "regions.release-delay-ticks", 60, 0, 12_000, "區塊離開範圍後，等幾個 tick 才卸下。太短會反覆分合。"),
            bool(yaml, "regions.precise-borders", true, "區域邊界只看區塊實際屬於誰，旁邊沒有區域的位置不會變成隱形牆，已載入的範圍內傳送都當場完成。關閉時照 Folia 的方式多留幾個區塊。"),
            bool(yaml, "regions.early-split", true, "兩邊遠到不會再合併時就分開。關閉時和 Folia 一樣，要多離開一段緩衝的距離才分開。"),
            bool(yaml, "regions.skip-failed-tasks", true, "伺服器排定的工作或世界更新的某一步碰到別的區域時，記錄後只放棄那一件；登入與傳送做到一半時會收拾好，必要時請玩家重新連線；生物、箱子這類方塊與玩家碰到別的區域時保留，下一個 tick 再試。關閉時和 Folia 相同，只適合和 Folia 比較時使用：整台伺服器會停止，或刪除那個生物、清掉箱子的內容、把玩家踢下線。"),
            bool(yaml, "regions.early-chunk-tasks", true, "外掛等待區塊載入時，在兩個 tick 之間就處理那個區塊，和 Paper 相同。沒有外掛在等的時候不影響排程。關閉時與 Folia 相同，每個區塊要等大約三個 tick。只在伺服器啟動時讀取。"),
            bool(yaml, "regions.wait-for-chunks", true, "結構方塊與拼圖方塊的範圍超出目前的區域時，先載入整個範圍再執行，會晚幾個 tick。關閉時和 Folia 相同，立刻執行，範圍太遠時會失敗。"),
            bool(yaml, "regions.park-idle-chunks", false, "實驗中。載入範圍外圈的區塊，裡面沒有任何東西會動時不影響區域大小，玩家靠得更近也能各自執行。有東西要改變它時才恢復。precise-borders 關閉時沒有作用。"),
            integer(yaml, "regions.park-delay-ticks", 1_200, 0, 12_000, "park-idle-chunks 開啟時，區塊進入外圈後等幾個 tick 才停放。太短的話，玩家經過的區塊會一直停放又恢復，多用 CPU。只在伺服器啟動時讀取。"),
            boolOrAuto(yaml, "regions.tasks-between-ticks", true, "玩家的操作（移動、點擊、攻擊等）與區域的工作一到就處理，不等下一個 tick，和 Paper、CanvasMC 相同。關閉時與 Folia 預設的 EDF 相同，每個操作平均多等 25 毫秒，傳送與載入區塊要多等幾個 tick。paper-global.yml 的 threaded-regions.scheduler 是 WORK_STEALING 時本來就會這樣做，這一項沒有作用。只在伺服器啟動時讀取。先前版本寫的 auto 和 true 相同。"),
            bool(yaml, "regions.spread-ticks", true, "把各區域執行 tick 的時間錯開。從同一個區域分出來的區域，每 50 毫秒會一起開始，互相搶快取與記憶體，每一個都變慢；錯開之後比較省 CPU。正在挪動的區域暫時是 19.9 TPS，不擠了就停在那裡；間隔與每個 tick 做的事都不變。關閉時和 Folia 相同，照原本的時間一起開始。")
        );
        this.plugins = new Plugins(
            bool(yaml, "plugins.allow-unsupported", true, "允許載入沒有標示支援區域執行緒的外掛。這些外掛會排隊執行，同一時間只有一個在跑。"),
            names(yaml, "plugins.native", "確定支援區域執行緒的外掛名稱，不排隊。填錯會造成資料錯誤。"),
            names(yaml, "plugins.queued", "強制排隊的外掛名稱。標示支援卻出問題時使用。"),
            auto.read("plugins.queue-known", "已經測出標示支援區域執行緒、直接執行時卻會少做事或出錯的外掛，true 是自動改成排隊執行，結果和 Paper 相同，啟動時主控台會列出是哪些外掛與原因；寫在 native 的外掛不受影響。false 是照外掛自己的標示直接執行。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。"),
            integer(yaml, "plugins.slow-warning-millis", 50, 0, 60_000, "外掛單次執行超過幾毫秒就記錄警告。0 代表不記錄。"),
            bool(yaml, "plugins.partial-searches", true, "標示支援的外掛查詢附近的實體時，範圍碰到別的區域也照常查詢，只是結果不包含那裡的實體，並留下記錄；用「附近沒有」決定要不要生成的外掛可能因此多生成。關閉時和 Folia 一樣丟出例外。"),
            bool(yaml, "plugins.shared-main-thread", true, "排隊的外掛不論在哪個區域執行，都看到同一條主執行緒，ThreadLocal 的內容也共用，和 Paper 相同。關閉時看到的是各區域自己的執行緒，自己記住主執行緒的外掛會出錯。"),
            auto.read("plugins.legacy-scheduler", "標示支援區域執行緒的外掛也可以使用 BukkitScheduler，排進去的同步工作會停住其他區域再執行。false 和 Folia 相同，呼叫時丟出例外。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同，外掛準備的替代做法才會照常執行。"),
            bool(yaml, "plugins.direct-core-calls", true, "排隊的外掛可以在任何地方直接呼叫伺服器核心的方法，例如播放粒子、找最近的玩家、引爆。關閉時和 Folia 相同，不在那個位置的區域裡呼叫會出錯，也只找得到同一個區域的玩家。"),
            bool(yaml, "plugins.suggest-queued", true, "標示支援區域執行緒的外掛第一次在錯誤的執行緒讀寫世界時，在主控台說明怎麼處理。只影響訊息。"),
            auto.read("plugins.borrow-regions", !this.regions.compact(), "true 是標示支援區域執行緒的外掛在錯誤的執行緒讀寫世界時，暫時停住其他區域讓它做完。第一次這樣做時最多短暫等 50 毫秒，還是輪不到的話外掛仍會看到例外。之後只有會這樣做的那種工作、那個指令、監聽者或生物行為會和排隊的外掛輪流執行，同一個外掛的其他部分不受影響，1 分鐘都沒有再這樣做就恢復，恢復之後又再犯的，每次加長一倍，最多約 17 小時；想完全避免例外，就把外掛加進 queued。外掛存取或建立世界之後，如果在同一個工作裡又等別的區域或全域執行緒做完某件事，所有區域會一起停到它放棄為止，主控台會說明是哪個外掛；改成 false 可以避免。false 和 Folia 相同，每次都丟出例外。auto 平常是 true；從 CanvasMC 換過來、而且 regions.compact 是 false 時是 false，和原本相同。"),
            bool(yaml, "plugins.paper-teleports", true, "排隊的外掛傳送對象時，細節和 Paper 相同：teleportAsync 會讓騎乘中的先下來，載著乘客的玩家不能換世界，已經離線的不觸發事件；玩家因傳送而下來時不會多一次傳送事件。teleportAsync 傳送的當下會停住其他區域。關閉時不停住，但這些情況的結果和 Paper 不同。"),
            bool(yaml, "plugins.paper-ownership", true, "排隊的外掛輪到自己執行時，用 isOwnedByCurrentRegion 或 isGlobalTickThread 詢問都會得到「是」，和 Paper 的主執行緒相同；有些外掛得到「否」就不做事。關閉時得到真正的答案，別的區域的玩家與位置是「否」。"),
            bool(yaml, "plugins.stopping-access", true, "關閉伺服器、停用外掛的時候，標示支援的外掛也和在 Paper 上一樣可以存取所有區域與全域的資料，不論哪一種外掛，停用時要求下一個 tick 執行的工作和 teleportAsync 都當場做完。這時所有區域都已經停止，不會有別人同時存取。關閉時與 Folia 相同，外掛停用時排的工作會被拒絕或不會執行，可能來不及存檔。plugins.allow-unsupported 是 false 時一律與 Folia 相同。"),
            bool(yaml, "plugins.async-access", true, "排隊執行的外掛在自己的執行緒或非同步工作裡，可以像在 Paper 上一樣讀寫實體、讀取方塊與修改世界設定。修改方塊、傳送、上下載具、丟出物品、打開或關閉畫面、加入與移除實體仍會丟出例外。標示支援的外掛用 BukkitScheduler 排的非同步工作，以及被排隊外掛的非同步工作呼叫時，也一樣。關閉時和 Folia 一樣，全部丟出例外。"),
            bool(yaml, "plugins.adaptive-queue", true, "主機很忙、執行緒醒得慢時，排隊的外掛先讓醒著的執行緒使用執行權，等得更久才指定給等最久的人，免得每次都在等人醒來。要等多久才指定，會依實際情況從 1 毫秒最多放寬到 30 毫秒。關閉時固定是 1 毫秒。"),
            bool(yaml, "plugins.folia-brand", true, "外掛詢問伺服器是否和 Folia 相容時回答是，這類外掛才會使用支援多區域的寫法。關閉時不承認，和沿用 Folia 但改了名稱的伺服器相同。"),
            bool(yaml, "plugins.world-metadata", true, "外掛可以在任何執行緒讀寫世界的 metadata。關閉時與 Folia 相同，只有全域區域可以，在玩家或方塊的事件裡使用會丟出例外。"),
            auto.read("plugins.default-permissions", "外掛宣告為所有人都有的權限，也登記給一般玩家。關閉時與 Folia 相同，執行中才加入的這類權限只登記給管理員，一般玩家收不到它的子權限。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。"),
            bool(yaml, "plugins.block-entity-count", true, "外掛可以查詢世界裡會執行的方塊實體（熔爐、漏斗等）數量，結果是接近的數字。關閉時與 Folia 相同，查詢會丟出例外。"),
            bool(yaml, "plugins.owned-chunk-callbacks", true, "外掛在別的執行緒用 getChunkAtAsync 要區塊時，接在後面的動作（thenAccept、thenApply、whenComplete 等）在擁有那個區塊的執行緒執行。關閉時與 Folia 相同，區塊剛好先載入完成時，動作會在外掛自己的執行緒執行，讀取方塊會失敗。"),
            integer(yaml, "plugins.sync-task-limit-millis", 250, 0, 60_000, "所有外掛在同一個 tick 裡的同步工作（BukkitScheduler）合計最多做幾毫秒。超過時，這個 tick 有 100 件以上的外掛開始落後：剩下的延後到之後的 tick，用剩餘的時間分批做，好幾個外掛落後時輪流，並在主控台記錄。不到 100 件的外掛照樣當場做完，所以只有幾件很久的工作時仍會超過。做的時候其他區域仍要停住。落後的外掛做完一個 tick 才前進，它的延遲工作也跟著晚，計時器在每個時間用滿的 tick 最多少輪到一次；自己的工作順序不變，一般工作的件數也不變；不同外掛之間的先後可能改變。每個 tick 新增的工作長期比這個時間多時追不上，延後的件數會一直增加，沒有上限，要調高這個數字或設成 0。停止伺服器時會先做完，最多 30 秒。0 代表不限制，和 Paper 一樣當場做完，工作太多時所有玩家都會停住。"),
            bool(yaml, "plugins.region-turns", true, "外掛的同步工作停住所有區域之後，先讓每個區域各走完一個 tick，再開始下一個全域 tick。讓出的時間不會比停住的久，最多 1 秒。平常停住的時間很短，不會多等。關閉時全域 tick 照自己的時間表開始，外掛很重時區域可能一直走不完一個 tick，玩家會一直停住。"),
            bool(yaml, "plugins.canvas-api", true, "提供 CanvasMC 的外掛 API，plugin.yml 或 paper-plugin.yml 寫了 canvas-supported: true 的外掛也算標示支援區域執行緒。排隊執行的外掛看不到這些類別。關閉時和 Folia 相同，標示不算數，所有外掛都找不到這些類別。"),
            blockStateSnapshots(yaml, canvas, announce),
            bool(yaml, "plugins.yield-while-waiting", true, "標示支援區域執行緒的外掛在區域執行緒上停下來等別的區域做完一件事（例如 CompletableFuture.join）時，等超過 50 毫秒，而且排隊的外掛或別的區域也在等它，就讓別人先走，做完再繼續，和在 Folia 上一樣等得到。關閉時兩邊可能互相等待，全伺服器一起停住，直到外掛自己放棄。只在有排隊執行的外掛時才有作用，沒有的話完全不改動外掛的類別。只在載入外掛時讀取。"),
            bool(yaml, "plugins.merge-recipe-updates", true, "外掛加入或移除配方時只記下改過了，下一次有人用到時才整理一次，重新送給玩家也合併成一次；其他區域同時在合成或燒東西時，查到的一定是完整的配方表。關閉時與 Folia 相同，每加一個就整份重算並重送給所有玩家：一次加幾百個會停住好幾秒，這段期間別的區域查配方可能出錯。"),
            bool(yaml, "plugins.scoreboard-api", true, "外掛可以建立計分板、目標與隊伍，並替玩家換計分板，和 Paper 相同。關閉時與 Folia 相同，這些呼叫會丟出 UnsupportedOperationException：側邊欄、名牌、計分板小遊戲這類外掛沒有作用或無法啟動，排隊執行的外掛也一樣。計分板的指令由 commands.extra-commands 決定。"),
            bool(yaml, "plugins.server-wide-tps", true, "外掛在任何執行緒都能查詢 TPS 與每個 tick 花的時間，不在任何區域時得到整台伺服器的數值，並提供 /mspt 指令。關閉時與 Folia 相同，只能查目前所在的區域，在其他執行緒查 TPS 會丟出例外，狀態面板與側邊欄上的 TPS 可能顯示不出來；沒有 /mspt。/tps 不受影響。")
        );
        this.parallel = new Parallel(
            bool(yaml, "parallel.enabled", true, "把單一區域內的唯讀計算分給閒置的執行緒。"),
            integer(yaml, "parallel.max-helpers", -1, -1, 256, "輔助執行緒上限。-1 代表依核心數決定。"),
            bool(yaml, "parallel.entity-tracker", true, "平行計算實體追蹤（決定哪些玩家看得到哪些實體）。"),
            bool(yaml, "parallel.pathfinding", true, "處理實體之前，先平行算好這個 tick 很可能用到的尋路。用到時位置、目標或方塊已經改變就重新計算，所以結果與關閉時相同。")
        );
        this.handoff = new Handoff(
            bool(yaml, "handoff.enabled", true, "高速移動的實體可以跨過區域邊界。關閉時與 Folia 相同，會停在邊界。"),
            integer(yaml, "handoff.chunk-loads-per-entity", 8, 1, 1024, "一個實體每個 tick 最多要求載入幾個區塊。"),
            integer(yaml, "handoff.chunk-loads-per-world", 64, 1, 65_536, "一個世界每個 tick 最多為移動中的實體載入幾個區塊。額度用完時，實體會晚一點到。"),
            integer(yaml, "handoff.max-chunks-per-move", 1024, 16, 65_536, "投射物一個 tick 內最多前進幾個區塊，其餘留到下一個 tick。")
        );
        this.worlds = new Worlds(
            bool(yaml, "worlds.runtime-changes", true, "外掛可以在伺服器執行中建立與卸載世界。期間所有區域會停住。關閉時與 Folia 相同，外掛會收到 UnsupportedOperationException。"),
            auto.read("worlds.stop-to-create", "標示支援區域執行緒的外掛建立世界時，true 是停住所有區域，外掛接著可以直接使用新的世界。false 和 CanvasMC 相同，只有全域執行緒在做，其他區域照常執行，外掛要把工作交給新世界的區域。有外掛需要排隊執行時一律停住。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。")
        );
        this.memory = new Memory(
            bool(yaml, "memory.shared-advancements", true, "進度與配方的觸發條件由所有玩家共用，用到時才替玩家建立自己的進度。關閉時與 Folia 相同，每位玩家登入時各自建立一份。"),
            bool(yaml, "memory.compact-sections", true, "區塊裡只有少數幾種方塊的 section 不建立用不到的對照表，沒有內容的共用一份。關閉時與 Folia 相同。"),
            bool(yaml, "memory.lazy-random-tick-index", true, "section 裡第一次有會隨機更新的方塊時才建立索引。關閉時與 Folia 相同，載入時就建立。"),
            bool(yaml, "memory.skip-unread-ranges", true, "不登記伺服器沒有讀取的三種玩家範圍。只有直接讀取核心內部類別的外掛可能需要關閉；關閉時與 Folia 相同。"),
            bool(yaml, "memory.track-offline-players", true, "記錄離線後仍留在記憶體裡的玩家，用 /lightcone offline 查看，可以找出沒有釋放玩家的外掛。只記名稱與時間，不會延長玩家物件留在記憶體的時間。"),
            bool(yaml, "memory.lazy-containers", true, "區塊載入時，箱子、木桶與界伏盒的物品先壓縮保留，第一次有人用到才解析，存檔內容不變。關閉時與 Folia 相同，載入時就解析。"),
            bool(yaml, "memory.release-retired-tasks", true, "實體消失後，外掛先前排在它身上的工作不會再執行，通知外掛之後就放掉。關閉時與 Folia 相同，外掛還留著這個實體時，工作也一起留在記憶體裡。"),
            bool(yaml, "memory.release-client-borders", true, "外掛用 setWorldBorder 給玩家看的邊界，在玩家離開後不再記著他。關閉時與 Folia 相同，外掛一直使用同一個邊界時，離開的玩家會留在記憶體裡。"),
            bool(yaml, "memory.heap-advice", true, "使用 ZGC 而且 -Xms 小於 -Xmx 時，啟動時印一行提醒。只影響訊息。關閉時與 Folia 相同，不提醒。")
        );
        this.performance = new Performance(
            bool(yaml, "performance.mob-counts", true, "計算自然生成的數量時，只有可能有生成成本的種類才查所在的生態域，結果和原版相同。關閉時與 Folia 相同，每一隻都查。"),
            bool(yaml, "performance.biome-lookup", true, "查生態域時直接使用已經完整載入的區塊，結果和原版相同；只有區塊正要卸載的那一小段時間，原版會重新計算，這裡仍用區塊裡存的。關閉時與 Folia 相同，每次都從區塊的載入狀態開始查。"),
            bool(yaml, "performance.block-effects", true, "實體碰到的方塊沒有任何效果時，不整理效果的清單，結果和原版相同。關閉時與 Folia 相同，每次都整理。"),
            bool(yaml, "performance.text-conversion", true, "外掛的文字（Adventure）和原版文字互相轉換時，純文字、顏色與粗體這類常見的內容直接對應，結果相同。關閉時與 Folia 相同，每次都先編碼成通用的格式再解讀一次。"),
            bool(yaml, "performance.harmless-blocks", true, "實體經過的方塊全部不會影響實體時，不再逐格檢查，結果和原版相同。火、壓力板、傳送門與液體這類方塊照常檢查。關閉時與 Folia 相同，每個實體每個 tick 都逐格檢查。"),
            bool(yaml, "performance.health-lookup", true, "生物自己記住目前的生命值，判斷牠是否活著時直接看，結果和原版相同。關閉時與 Folia 相同，每次都從同步給玩家的資料裡查。"),
            bool(yaml, "performance.data-lookup", true, "外掛用 PersistentDataContainer 查實體、區塊或方塊上的資料時，沒有那個鍵就不必查整張表，結果和 Paper 相同。關閉時與 Folia 相同，每次都查。"),
            bool(yaml, "performance.entity-lists", true, "外掛列出整個世界的實體時，先把每個實體要看的資料讀過一遍，減少等記憶體的時間，結果相同。關閉時與 Folia 相同，逐個讀取。")
        );
        this.travel = new Travel(
            auto.read("travel.keep-open-screens", "玩家傳送到同一個世界的其他區域時，true 是開著的畫面、游標與合成格的物品都照原版保留；false 與 Folia 相同，傳送前一律關閉，不通知外掛與用戶端。auto 平常是 true；從 CanvasMC 換過來時照它的做法，傳送到還沒載入的遠處之前關閉，並通知外掛與用戶端。"),
            auto.read("travel.paper-respawn", "玩家死亡後重生、看完終界片尾回到主世界時和 Paper 相同：外掛給的飛行能力會重設，滲漿、織網等死亡時的效果會發生，沒有打開畫面就不會觸發關閉畫面的事件。關閉時與 Folia 相同，保留飛行能力、沒有這些效果，並多一次關閉事件。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。"),
            fromCanvas(yaml, "travel.loading-screen", "true 是玩家傳送到遠處或別的世界時，一離開原地就顯示載入畫面，到達後才消失。false 和 Paper、Folia 相同，等目的地準備好才換過去，傳到同一個世界的遠處時沒有載入畫面。傳到附近已經載入的地方時都不顯示。auto 是照 CanvasMC 的 display-world-load-screen-for-cross-region-transfers，沒有它的設定檔時是 false。",
                canvas, "display-world-load-screen-for-cross-region-transfers", true, false).announce("傳送時先顯示載入畫面", announce),
            bool(yaml, "travel.keep-velocity", true, "外掛用 teleportAsync 傳送玩家或實體，並指定保留速度時，抵達後照原本的速度繼續移動，和 Paper 相同。關閉時與 Folia 相同，不理會這個指定，抵達後一律停下來；彈射板、傳送門這類外掛會少了衝出去的效果。只影響 teleportAsync。"),
            bool(yaml, "travel.align-shulkers", true, "界伏蚌傳送到別的世界時對齊方塊的中央，和原版相同。關閉時與 Folia 相同，停在指定的座標。"),
            bool(yaml, "travel.after-events", true, "標示支援區域執行緒的外掛在事件裡用 teleportAsync 把玩家以外的實體傳到別的區域或世界時，等這個動作做完，下一個 tick 再傳送，和 Paper 相同。關閉時與 Folia 相同，當場移走，物品可能複製或遺失：羊毛剪下來，傳走的羊卻還有毛。"),
            bool(yaml, "travel.remove-far-hooks", true, "浮標勾到的玩家或實體傳送到同一個世界的其他區域時，浮標消失，和 Paper 相同。關閉時與 Folia 相同，浮標脫鉤掉下來。"),
            bool(yaml, "travel.record-nether-entry", true, "用指令、外掛等方式從主世界傳送到地獄時，也記下進入的位置，回到主世界時可以完成「曲速泡泡」進度，和 Paper 相同。關閉時與 Folia 相同，只有走傳送門才記。")
        );
        this.entities = new Entities(
            bool(yaml, "entities.section-boxes", true, "查詢範圍內的實體時，先用連續存放的碰撞範圍排除碰不到的。結果與關閉時相同。"),
            bool(yaml, "entities.sensor-sort", true, "生物感測附近的實體時，每個實體只算一次距離再排序。結果與關閉時相同。"),
            bool(yaml, "entities.target-search", true, "生物找攻擊目標時，只對可能改變結果的對象檢查視線。結果與關閉時相同，只有一種例外：生物因為附近的玩家離開、換世界，或自己被外掛移走而暫停活動時，會沿用先前的視線結果，直到它再次查看那個對象；這段時間中間的方塊改變了，結果可能不同。"),
            bool(yaml, "entities.brain-steps", true, "村民這類生物每個 tick 會嘗試幾十種行為，先用記憶的有無排除不可能開始的。結果與關閉時相同。"),
            bool(yaml, "entities.poi-search", true, "村民搜尋床、工作站與鐘時，用固定大小的表記錄找過的範圍。結果與關閉時相同。")
        );
        this.time = new Time(
            bool(yaml, "time.clocks-catch-up", true, "伺服器落後時，日夜時鐘和遊戲時間補上相同的刻數。關閉時與 Folia 相同，日夜會越來越慢；流浪商人這類以整個世界計時的生物也會跟著變慢。")
        );
        this.commands = new Commands(
            bool(yaml, "commands.teleport-keeps-rotation", true, "傳送指令沒有指定方向時，保留玩家原本的方向；傳送到另一個實體時使用對方的方向，和原版相同。關閉時與 Folia 相同，方向會歸零。"),
            bool(yaml, "commands.restart", true, "提供 /restart 指令，全部存檔後才執行 spigot.yml 的 restart-script，並用 messages.restart 踢出玩家。關閉時與 Folia 相同，沒有這個指令；外掛呼叫重新啟動時，可能來不及存檔就結束，遺失最近的進度，也可能卡住不結束。"),
            bool(yaml, "commands.block-and-proxied-senders", true, "所有外掛都可以用指令方塊或代理的身分執行指令。關閉時只有排隊執行的外掛可以，其他外掛和在 Folia 上一樣收到例外。"),
            auto.read("commands.command-blocks", "server.properties 的 enable-command-block 開啟時，指令方塊與指令方塊礦車會執行指令。關閉時與 Folia 相同，指令方塊沒有作用。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。"),
            auto.read("commands.functions", "資料包可以自己執行函式，包括啟動時、每個 tick、進度獎勵、附魔效果與排定的函式。關閉時與 Folia 相同，都不執行；管理員仍可以用 /function 執行（需要 commands.extra-commands）。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。"),
            bool(yaml, "commands.extra-commands", true, "提供 Folia 停用的管理指令：bossbar、clone、compute、data、datapack、debug、dialog、function、item、loot、reload、return、schedule、scoreboard、spectate、spreadplayers、tag、team、teammsg、tick、trigger、waypoint、save-all。關閉時與 Folia 相同，輸入這些指令會說找不到；指令方塊與資料包的函式也用不到它們，用到的函式會載入失敗。需要 plugins.allow-unsupported 開啟，那一項關閉時沒有這些指令。"),
            auto.read("commands.wait-for-targets", "從主控台給玩家物品這類指令，對象在別的區域時，true 是停住所有區域、當場做完，結果和 Paper 相同。false 和 CanvasMC 相同，give、effect、tp、setblock、time 這類指令交給對象所在的區域執行，前面加上 execute as、execute at 時也一樣；其他區域不會停下來，但指令結束時對方可能還沒收到。計分板、隊伍、data 這類指令一律停住所有區域。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。")
        );
        this.scoreboards = new Scoreboards(
            bool(yaml, "scoreboards.team-effects", true, "隊伍和原版一樣有作用：同隊的友傷與碰撞、名稱與發光的顏色、看得到隱形的隊友、死亡訊息給誰看，以及 paper-global.yml 的 enable-player-collisions；玩家登入時會收到整份計分板。關閉時與 Folia 相同，隊伍還在，但伺服器把每個人都當成沒有隊伍；剛登入的玩家看不到已經顯示的側邊欄與隊伍顏色。")
        );
        this.crashProtection = new CrashProtection(
            bool(yaml, "crash-protection.players-moved-while-tracked", true, "外掛在玩家開始看見某個實體的事件裡把玩家傳走時，伺服器照常執行。關閉時與 Folia 相同，整台伺服器可能因此停止。"),
            bool(yaml, "crash-protection.players-leaving-while-tracked", true, "外掛在同一個事件裡把玩家或實體傳到別的區域後，不再送出那個實體。關閉時與 Folia 相同，玩家畫面上會留下已經不在的實體；實體是裝著地圖的展示框時，整台伺服器會停止。"),
            bool(yaml, "crash-protection.misplaced-entities", true, "實體的座標因為錯誤而指到別的區域時，拉回它所在的區塊並留下紀錄；區域分開時找不到某項資料屬於哪一邊，就交給其中一個新的區域。關閉時與 Folia 相同，只適合和 Folia 比較時使用：這個實體下一次移動，或找不到歸屬時，整台伺服器會停止。要完全相同，crash-protection.finish-region-changes 也要關閉。"),
            bool(yaml, "crash-protection.delay-teleports", true, "實體正要加入世界、正要換區塊，或玩家還在加入途中時，外掛的傳送延後一個 tick。關閉時與 Folia 相同，整台伺服器會停止。"),
            bool(yaml, "crash-protection.verify-arrivals", true, "玩家或實體傳送抵達時核對座標與載具，被改掉就改回來；玩家離開後，原本的區域才發生的錯誤只留下紀錄。關閉時與 Folia 相同，這些情況會讓整台伺服器停止，或把玩家踢下線。"),
            bool(yaml, "crash-protection.reject-foreign-moves", true, "外掛直接改變別的區域的實體，或正在傳送、重生、登入的玩家與實體的位置時，位置維持不變，並在主控台寫出是哪個外掛；Folia 會丟出例外的情況仍會丟出相同的例外。關閉時與 Folia 相同，座標會先被改掉，實體抵達時可能讓整台伺服器停止。"),
            bool(yaml, "crash-protection.finish-region-changes", true, "區域合併或分割時，有資料搬移失敗，或區域的登記對不起來時，記錄錯誤並把其他資料搬完。關閉時與 Folia 相同，新的區域會沒有登記，當下或之後附近的區塊載入時，整台伺服器會停止。"),
            bool(yaml, "crash-protection.keep-core-parts", true, "外掛把伺服器的排程器換成自己的時，核心仍使用原本的，外掛拿到的是它換上去的。關閉時核心也會用外掛換上去的，類別不同時整台伺服器會停止，而且可能來不及存檔。"),
            bool(yaml, "crash-protection.prepare-classes", true, "啟動時先準備好所有事件，以及處理錯誤時才會用到的程式，外掛無限呼叫自己時，伺服器照常執行。關閉時與 Folia 相同，要用到時才準備；那時堆疊剛好用完的話，之後生物出錯或水往下流這類事情就會讓整台伺服器停止。"),
            bool(yaml, "crash-protection.stop-endless-events", true, "外掛在事件裡做的事又觸發事件，一直重複到堆疊快用完時，不再往下通知外掛，並記錄是哪個事件與外掛。關閉時與 Folia 相同，會執行到堆疊用完；剛好停在伺服器改到一半的地方時，整台伺服器會停止。"),
            bool(yaml, "crash-protection.reserve-stack", true, "載入區塊、傳送實體或排入區域的工作之前，先確認堆疊還夠做完整件事；外掛無限呼叫自己而不夠時不開始做，直接對外掛丟出 StackOverflowError。關閉時與 Folia 相同，做到一半才用完時，整台伺服器可能停住，或正在傳送的實體消失。"),
            bool(yaml, "crash-protection.finish-disconnects", true, "玩家離線、伺服器存檔或關閉時，其中一步失敗只留下紀錄，其他步驟照常做完：玩家會離開世界，資料會存檔，伺服器會關閉。關閉時與 Folia 相同，後面的步驟都不做，只適合和 Folia 比較時使用：整台伺服器可能停止，同一個玩家再也登入不了，背包、載具或世界資料可能沒有存到，關閉伺服器也可能停在一半。"),
            bool(yaml, "crash-protection.redo-teleport-confirmations", true, "玩家的用戶端確認傳送時，目的地剛好分到別的區域，就再傳送一次到同一個位置。關閉時與 Folia 相同，玩家會被踢下線，理由是收到無效的移動封包；只適合和 Folia 比較時使用。")
        );
        this.saving = new Saving(
            bool(yaml, "saving.autosave-shared-data", true, "依 bukkit.yml 的 ticks-per.autosave，定期儲存計分板、天氣、時間、突襲、龍戰這類整個世界共用的資料。關閉時與 Folia 相同，只定期儲存地圖，其他等到正常關機才存；伺服器當機會退回上次開機時的內容。"),
            bool(yaml, "saving.protect-shared-data", true, "共用資料的檔案讀不出來時，先備份再寫入新的內容；寫入失敗時下次再試。關閉時與 Folia 相同，讀不出來的檔案會直接被蓋掉，資料找不回來；某次寫入失敗後可能不再存檔。"),
            bool(yaml, "saving.protect-player-data", true, "玩家的資料檔讀不出來時拒絕登入，檔案保持原樣；進度與統計讀不出來時先備份。關閉時與 Folia 相同，會當成新玩家登入，離線時用空的背包蓋掉原本的資料。"),
            bool(yaml, "saving.protect-chunk-data", true, "區塊的地形、實體或興趣點讀不出來時，硬碟上的資料保持原樣，那個區塊暫時不存檔，並在主控台寫出檔案與位置。關閉時與 Folia 相同，當成沒有資料：地形重新生成，生物與箱子不見，存檔時蓋掉原本的內容，再也救不回來。只適合和 Folia 比較時使用。"),
            bool(yaml, "saving.load-without-lock", true, "第一次讀取共用資料時，外掛可以同時讀取別的資料。關閉時與 Folia 相同，這種外掛會遇到 Recursive update 例外，或讓伺服器卡住。"),
            bool(yaml, "saving.fast-shutdown", true, "停止伺服器時，等所有區域都停住，就用全部的核心壓縮區塊，並同時等待全部的檔案寫入硬碟。存檔內容不受影響。停用這項設定時與 Folia 相同，依 paper-global.yml 的執行緒數壓縮，檔案一次等一個，玩家很分散時會停很久。"),
            bool(yaml, "saving.players-first-on-shutdown", true, "停止伺服器時先存玩家再存區塊，和 Paper 相同。區塊還沒存完就被面板強制結束時，玩家的背包與位置已經存好。停用這項設定時與 Folia 相同，玩家最後才存。"),
            bool(yaml, "saving.save-all-by-region", true, "/save-all 由各區域在自己的 tick 存檔，其他區域照常執行，全部存完才回報。關閉時所有區域都停下來，由一條執行緒依序存完，載入的區塊越多停越久。外掛代為執行時一律停下來，當場存完。Folia 沒有這個指令。"),
            bool(yaml, "saving.background-player-data", true, "玩家離線或自動存檔時，玩家資料、統計與進度在背景寫入硬碟，區域不必等。登入前會先等同一位玩家的檔案寫完；外掛要求存檔、/save-all 與關閉伺服器都會等到寫完。關閉時與 Folia 相同，由區域執行緒寫入，硬碟忙的時候整個區域會停住。")
        );
        this.threads = new Threads(
            bool(yaml, "threads.use-more-cores", true, "paper-global.yml 的 threaded-regions.threads 是自動（-1）時，用四分之三的核心執行區域。關閉時照 Folia 的方式計算，16 個邏輯核心只開 2 條。"),
            bool(yaml, "threads.honor-catchup-ticks", true, "paper-global.yml 的 misc.catchup-ticks 有作用：有設定時，落後的區域會補跑 tick。關閉時與 Folia 相同，那個設定沒有作用，落後的時間一次算完。")
        );
        this.connections = new Connections(
            bool(yaml, "connections.honor-player-shuffle", true, "spigot.yml 的 settings.player-shuffle 有作用，依設定的間隔打亂處理玩家的順序。關閉時與 Folia 相同，每個 tick 都打亂。"),
            bool(yaml, "connections.joins-per-tick", true, "paper-global.yml 的 misc.max-joins-per-tick 是每個 tick 可以登入幾人，和 Paper 相同。關閉時與 Folia 相同，變成同時登入中的人數上限，停在資源包畫面的玩家會擋住其他人。"),
            bool(yaml, "connections.reset-position-on-join", true, "玩家剛進服時，從伺服器放他的位置開始檢查移動。關閉時與 Folia 相同，連線很快的玩家，第一步可能被判成移動太快而拉回原位，主控台會出現 moved too quickly。"),
            bool(yaml, "connections.vanilla-player-limit", true, "server.properties 的 max-players 只算進入世界的玩家，每位算一次，和原版相同。關閉時與 Folia 相同，登入途中也占名額，進入世界前的檢查還會把自己算進去：最後一個名額進不去，好幾個人同時登入時可能全部被擋。")
        );
        this.network = new Network(
            fromCanvas(yaml, "network.lenient-keepalive", "伺服器每秒向用戶端確認一次連線。true 是寬鬆的做法：回應的順序不對、重複或晚到都不斷線，連續 30 次（平常是 30 秒）都沒有有效的回應才斷線，適合網路不穩的玩家。false 和 Paper、Folia 相同，順序不對或認不得的回應會立刻斷線。auto 是照 CanvasMC 的 networking.purpur-alternative-keepalive，沒有它的設定檔時是 false。",
                canvas, "networking.purpur-alternative-keepalive", false, false).announce("寬鬆的連線確認", announce),
            fromCanvas(yaml, "network.filter-velocity", "true 是定期同步實體時，只有掉落物、終界之眼、魷魚、界伏蚌飛彈與終界龍還會單獨送出速度，流量比較少。其他實體的位置照常同步，擊退、火球與剛出現時的速度也照送。false 和 Paper、Folia 相同，每種實體的速度都送。auto 是照 CanvasMC 的 networking.filter-velocity-packet，沒有它的設定檔時是 false。",
                canvas, "networking.filter-velocity-packet", false, false).announce("只送用得到的速度封包", announce)
        );
        this.events = new Events(
            bool(yaml, "events.pre-login", true, "玩家登入時觸發舊的 PlayerPreLoginEvent。關閉時與 Folia 相同，不觸發；只用這個事件的封鎖名單或白名單外掛會失效，任何人都進得來。"),
            bool(yaml, "events.spawn-location", true, "玩家加入時觸發 PlayerSpawnLocationEvent，外掛可以決定出現的位置。關閉時與 Folia 相同，不觸發。"),
            bool(yaml, "events.conversations", true, "外掛可以在聊天欄向玩家提問並讀取回答（Conversation API）。關閉時與 Folia 相同，玩家回答時會出錯。"),
            bool(yaml, "events.sync-chat", true, "玩家聊天時觸發舊的 PlayerChatEvent 與 ChatEvent。關閉時與 Folia 相同，不觸發；只用這些事件的聊天過濾外掛沒有作用。"),
            auto.read("events.native-plugins", "標示支援區域執行緒的外掛，也收得到 Folia 不觸發的事件：傳送、換世界、重生、傳送門、進服位置、自動存檔、用 unloadWorldAsync 卸載世界，以及上面幾項舊事件。關閉時只有排隊執行的外掛收得到。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同，從來沒有執行過的處理函式才不會突然開始執行；這時 /save-all 與 World.save() 的 WorldSaveEvent 也只通知排隊執行的外掛。"),
            auto.read("events.check-unheard", "外掛在錯誤的執行緒觸發事件，而且沒有任何外掛監聽它時，true 是和 Paper、Folia 相同，丟出例外；false 和 CanvasMC 相同，當作沒有發生。有外掛監聽時一律丟出例外。auto 平常是 true；從 CanvasMC 換過來時是 false，和原本相同。")
        );
        this.managementServer = new ManagementServer(
            bool(yaml, "management-server.run-requests", true, "執行伺服器管理協定（server.properties 的 management-server-enabled）收到的請求。關閉時與 Folia 相同，幾乎所有請求都會失敗。")
        );
        this.cpu = new Cpu(
            bool(yaml, "cpu.region-placement", false, "重的區域盡量留在同一條執行緒；執行緒不夠用時，依上次開始的時間排隊，讓最慢的區域不會越排越後面；全域區域用不到多少時間，由它先執行。執行緒夠用時不影響順序。paper-global.yml 的 scheduler 是 EDF 或 AFFINITY 時有作用，WORK_STEALING 時沒有作用。關閉時與 Folia 相同，也不統計每個區域的負載。"),
            affinity(yaml, "cpu.affinity", "限制執行區域的執行緒可以使用哪些核心，只支援 Linux 實體機。off：由作業系統安排，與 Folia 相同。l3：留在同一組 L3。core：各自使用一顆實體核心，同一台機器有其他忙碌的程式，或執行緒比核心多時會變慢。auto：有兩組以上的 L3 時用 l3。大小核混合的處理器會當成每顆都一樣快，不建議開；ARM 虛擬機認不出來，請自己關閉。外掛另外下載的函式庫可能問到較少的處理器數。處理 tick 之間工作的執行緒不綁定。")
        );
        final Set<String> autoWorldKeys = new HashSet<>();
        new WorldSettings(new WorldSettings.Source() {
            @Override
            public boolean read(final String key, final boolean fallback, final String comment) {
                return bool(yaml, WORLDS + ".default." + key, fallback, comment);
            }

            @Override
            public boolean readAuto(final String key, final String comment) {
                autoWorldKeys.add(key);
                return auto.read(WORLDS + ".default." + key, comment);
            }
        });
        yaml.setComments(WORLDS, List.of("可以分世界設定的項目。default 是所有世界的預設值；要讓某個世界不同時，加上世界名稱，只寫要改的項目，例如：", "  minecraft:the_nether:", "    locator-bar: false"));
        this.checkWorlds(autoWorldKeys);
        if (!auto.adopted.isEmpty()) {
            LOGGER.info("從 CanvasMC 換過來，這幾項照它的做法：{}。要改用 LightCone 在其他伺服器的預設做法，就在 config/lightcone.yml 寫 true", String.join("、", auto.adopted));
        }
        if (!auto.kept.isEmpty()) {
            LOGGER.info("從 CanvasMC 換過來，但 config/lightcone.yml 裡這幾項寫了 true，所以和原本不同：{}。要照 CanvasMC 的做法，就改成 auto", String.join("、", auto.kept));
        }
    }

    public static LightConeConfig get() {
        return instance;
    }

    /**
     * 每個世界建立時呼叫一次。
     *
     * @param names 這個世界可以用的名稱，前面的優先
     */
    public WorldSettings world(final String... names) {
        return new WorldSettings(new WorldSettings.Source() {
            private Object chosen(final String key) {
                for (final String name : names) {
                    final String path = WORLDS + "." + name + "." + key;
                    if (LightConeConfig.this.yaml.isSet(path)) {
                        return LightConeConfig.this.yaml.get(path);
                    }
                }
                return LightConeConfig.this.yaml.get(WORLDS + ".default." + key);
            }

            @Override
            public boolean read(final String key, final boolean fallback, final String comment) {
                return this.chosen(key) instanceof final Boolean chosen ? chosen : fallback; // 寫錯的項目在 checkWorlds 就停止啟動了
            }

            @Override
            public boolean readAuto(final String key, final String comment) {
                return this.read(key, !LightConeConfig.this.compat.likeCanvas(), comment);
            }

            @Override
            public boolean adoptsCanvas(final String key) {
                return LightConeConfig.this.compat.likeCanvas() && !(this.chosen(key) instanceof Boolean);
            }
        });
    }

    /** 啟動時就指出寫錯的項目。世界可能之後才建立，所以不檢查名稱。 */
    private void checkWorlds(final Set<String> autoKeys) {
        final ConfigurationSection worlds = this.yaml.getConfigurationSection(WORLDS);
        final Set<String> known = this.yaml.getConfigurationSection(WORLDS + ".default").getKeys(false);
        for (final String path : worlds.getKeys(true)) {
            if (worlds.isConfigurationSection(path)) {
                continue;
            }
            // 世界名稱裡可能有句點
            final String key = path.substring(path.lastIndexOf('.') + 1);
            if (worlds.get(path) == null && !known.contains(key)) {
                continue; // 只寫了世界名稱，底下還沒有項目
            }
            if (!path.startsWith("default.") && known.contains(key)) {
                if (autoKeys.contains(key)) {
                    chosen(worlds.get(path), WORLDS + "." + path);
                } else {
                    bool(worlds.get(path), WORLDS + "." + path);
                }
            } else if (!known.contains(key)) {
                LOGGER.warn("config/lightcone.yml 的 {}.{} 不是可以分世界設定的項目，沒有作用", WORLDS, path);
            }
        }
    }

    /** 外掛沒有指定時，讀取方塊得到方塊實體的副本，不是本體。 */
    public static boolean blockStateSnapshots() {
        return blockStateSnapshots;
    }

    /** CanvasMC 的設定檔在同一個資料夾。 */
    public static void load(final Path file) {
        load(file, file.resolveSibling(CanvasSettings.FILE_NAME));
    }

    /** 讀取設定並把缺少的項目補上預設值。讀取失敗時停止啟動，不可以默默改用預設值。 */
    public static void load(final Path file, final Path canvasFile) {
        final YamlConfiguration yaml = new YamlConfiguration();
        final boolean first = !Files.exists(file);
        try {
            if (!first) {
                yaml.loadFromString(Files.readString(file));
            }
        } catch (final IOException | InvalidConfigurationException ex) {
            throw new IllegalStateException("無法讀取 " + file + "，請修正後再啟動", ex);
        }
        final String before = yaml.saveToString();
        final Path marker = file.resolveSibling(MARKER);
        final String mark = readMark(marker);
        // 執行過一次之後，這個核心自己也會寫入 threaded-regions，所以照第一次判斷的結果
        final boolean fromFolia = mark != null ? mark.contains(FROM_FOLIA)
            : first && !Files.exists(canvasFile) && ranFolia(file.resolveSibling("paper-global.yml"));
        if (first && fromFolia) {
            yaml.set("events.native-plugins", false); // 寫進檔案，之後照檔案
            LOGGER.info("這台伺服器原本使用 Folia（config/paper-global.yml 有 threaded-regions），所以標示支援區域執行緒的外掛和原本一樣，收不到傳送、換世界、重生這類 Folia 不觸發的事件。要讓這些外掛也收到，就在 config/lightcone.yml 把 events.native-plugins 改成 true");
        }
        final LightConeConfig loaded = new LightConeConfig(yaml, canvasFile);
        yaml.options().setHeader(List.of("LightCone 設定。改完要重新啟動伺服器。"));
        final String after = yaml.saveToString();
        boolean saved = true;
        if (!after.equals(before)) {
            try {
                Files.createDirectories(file.toAbsolutePath().getParent());
                Files.writeString(file, after);
            } catch (final IOException ex) {
                saved = false;
                LOGGER.warn("無法寫入 {}，這次仍使用讀到的設定", file, ex);
            }
        }
        if (saved && mark == null) { // 設定沒有存下來時，下次啟動還要再判斷一次
            leaveMark(marker, fromFolia);
        }
        instance = loaded;
        blockStateSnapshots = loaded.plugins.blockStateSnapshots();
        if (loaded.memory.heapAdvice()) {
            HeapAdvice.announce();
        }
    }

    /** @return 記號的內容；這個核心還沒有在這裡執行過時是 null */
    private static @Nullable String readMark(final Path marker) {
        try {
            return Files.exists(marker) ? Files.readString(marker) : null;
        } catch (final IOException ex) {
            LOGGER.debug("Cannot read {}", marker, ex);
            return ""; // 有記號，只是讀不到
        }
    }

    /** 留下記號，代表這個核心在這裡執行過。從還沒有記號的版本更新時也要留下。 */
    private static void leaveMark(final Path marker, final boolean fromFolia) {
        try {
            Files.writeString(marker, "# 這個資料夾執行過 LightCone。刪掉設定檔重新產生時，靠這個檔案分辨伺服器原本使用的是不是 Folia，請留著。\n"
                + (fromFolia ? FROM_FOLIA + "\n" : ""));
        } catch (final IOException ex) {
            LOGGER.debug("Cannot write {}", marker, ex);
        }
    }

    /**
     * 只在這個核心第一次執行時判斷：執行過一次之後，它自己也會寫入同一段設定。
     *
     * @param global Paper 的全域設定檔；只有 Folia 與以它為基礎的核心會寫入 threaded-regions
     */
    private static boolean ranFolia(final Path global) {
        final YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(Files.readString(global));
        } catch (final IOException | InvalidConfigurationException ex) {
            return false; // 沒有這個檔案，或內容壞了；壞掉時 Paper 之後會說明
        }
        return yaml.isConfigurationSection("threaded-regions");
    }

    private static boolean blockStateSnapshots(final YamlConfiguration yaml, final CanvasSettings canvas, final boolean announce) {
        final Choice choice = fromCanvas(yaml, "plugins.block-state-snapshots", "外掛用 getState() 讀取箱子、告示牌、生怪磚這類方塊時，true 是給副本，和 Paper、Folia 相同，外掛改完要呼叫 update() 才會生效；false 是直接給世界裡的那一個，和 CanvasMC 的預設相同，改了立刻生效。auto 是照 CanvasMC 的 config/canvas-server.yml，沒有那個檔案時給副本。",
            canvas, "tile-entity-snapshot-creation", false, true);
        if (announce) {
            LOGGER.info("外掛讀取方塊資料時給{}（依據：{}）", choice.value() ? "副本" : "世界裡的方塊實體", choice.source());
        }
        return choice.value();
    }

    /** @param source 給使用者看的依據 */
    private record Choice(boolean value, String source) {

        private boolean announce(final String name, final boolean announce) {
            if (announce && this.value) {
                LOGGER.info("{}：開啟（依據：{}）", name, this.source);
            }
            return this.value;
        }
    }

    /**
     * 可以照 CanvasMC 設定的項目。寫進檔案的預設值是 auto，才分得出使用者有沒有自己選。
     *
     * @param canvasDefault CanvasMC 的檔案裡沒有這一項時，它使用的值
     * @param fallback 沒有 CanvasMC 的設定檔時使用的值，和 Paper 相同
     */
    private static Choice fromCanvas(final YamlConfiguration yaml, final String path, final String comment, final CanvasSettings canvas,
                                     final String canvasKey, final boolean canvasDefault, final boolean fallback) {
        final Choice chosen = chosen(yaml, path, comment);
        if (chosen != null) {
            return chosen;
        }
        final Boolean imported = canvas.bool(canvasKey, canvasDefault);
        return imported == null ? new Choice(fallback, "預設值，和 Paper 相同") : new Choice(imported, "CanvasMC 的 " + CanvasSettings.FILE_NAME);
    }

    /** CanvasMC 固定照 Folia 那樣做、沒有對應設定的項目。從它換過來的伺服器，外掛與玩家都已經照那個做法運作。 */
    private static final class CanvasDefaults {
        private final YamlConfiguration yaml;
        private final boolean likeCanvas;
        /** 沒有自己選，所以照 CanvasMC 的項目。 */
        private final List<String> adopted = new ArrayList<>();
        /** 檔案裡寫了 true，所以沒有照 CanvasMC 的項目。 */
        private final List<String> kept = new ArrayList<>();

        private CanvasDefaults(final YamlConfiguration yaml, final boolean likeCanvas) {
            this.yaml = yaml;
            this.likeCanvas = likeCanvas;
        }

        private boolean read(final String path, final String comment) {
            return this.read(path, true, comment);
        }

        /** @param same 照 CanvasMC 的做法時，結果是不是真的和它相同；不是的話仍使用平常的值 */
        private boolean read(final String path, final boolean same, final String comment) {
            final Choice chosen = chosen(this.yaml, path, comment);
            if (chosen != null) {
                if (this.likeCanvas && chosen.value()) {
                    this.kept.add(path);
                }
                return chosen.value();
            }
            final boolean adopts = this.likeCanvas && same;
            if (adopts) {
                this.adopted.add(path);
            }
            return !adopts;
        }
    }

    /** @return 使用者自己選的值；寫 auto 時是 {@code null} */
    private static Choice chosen(final YamlConfiguration yaml, final String path, final String comment) {
        return chosen(value(yaml, path, "auto", comment), path);
    }

    private static Choice chosen(final Object value, final String path) {
        if (value instanceof final Boolean chosen) {
            return new Choice(chosen, "config/lightcone.yml 的 " + path);
        }
        if (!"auto".equals(value)) {
            throw invalid(path, value, " auto、true 或 false");
        }
        return null;
    }

    /** 和 {@link #bool} 相同，也接受先前版本寫進檔案的 auto。 */
    private static boolean boolOrAuto(final YamlConfiguration yaml, final String path, final boolean fallback, final String comment) {
        final Choice chosen = chosen(value(yaml, path, fallback, comment), path);
        return chosen == null ? fallback : chosen.value();
    }

    private static boolean bool(final YamlConfiguration yaml, final String path, final boolean fallback, final String comment) {
        return bool(value(yaml, path, fallback, comment), path);
    }

    private static boolean bool(final Object value, final String path) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        throw invalid(path, value, "true 或 false");
    }

    private static int integer(final YamlConfiguration yaml, final String path, final int fallback, final int min, final int max, final String comment) {
        final Object value = value(yaml, path, fallback, comment);
        if (value instanceof Integer number && number >= min && number <= max) {
            return number;
        }
        throw invalid(path, value, min + " 到 " + max + " 的整數");
    }

    private static CpuAffinity.Mode affinity(final YamlConfiguration yaml, final String path, final String comment) {
        final Object value = value(yaml, path, "off", comment);
        final String name = Boolean.FALSE.equals(value) ? "off" : String.valueOf(value); // 沒有加引號的 off 在 YAML 是 false
        for (final CpuAffinity.Mode mode : CpuAffinity.Mode.values()) {
            if (mode.name().equalsIgnoreCase(name)) {
                return mode;
            }
        }
        throw invalid(path, value, " off、l3、core 或 auto");
    }

    private static Set<String> names(final YamlConfiguration yaml, final String path, final String comment) {
        final Object value = value(yaml, path, List.of(), comment);
        if (value instanceof List<?> list) {
            return list.stream().map(name -> String.valueOf(name).toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        }
        throw invalid(path, value, "清單");
    }

    private static Object value(final YamlConfiguration yaml, final String path, final Object fallback, final String comment) {
        if (!yaml.isSet(path)) {
            yaml.set(path, fallback);
        }
        yaml.setComments(path, List.of(comment));
        return yaml.get(path);
    }

    private static IllegalStateException invalid(final String path, final Object value, final String expected) {
        return new IllegalStateException("config/lightcone.yml 的 " + path + " 必須是" + expected + "，目前是 " + value);
    }
}
