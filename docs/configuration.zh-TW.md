# 設定

[<kbd>English</kbd>](configuration.md) <kbd><b>繁體中文</b></kbd>

設定檔是 `config/lightcone.yml`，伺服器第一次啟動時會建立，每一項都有註解。註解與主控台的訊息目前只有中文。設定檔只在啟動時讀一次，改完要重新啟動。

這裡列出所有設定。大部分是用來關閉一項和 Folia 不同的行為；除非說明另外寫明，關閉後的行為和 Folia 相同。預設值適合一般伺服器。

值的類型不對或超出範圍時，伺服器不會啟動，主控台會指出是哪一項。

## 區域大小

寫在 `regions` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `compact` | `auto` | 只有完整載入的區塊才影響區域大小，區域比較小，玩家比較不會擠在同一個區域。關閉時與 Folia 相同。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同：縮小之後，外掛直接讀寫幾百格外的位置時，那裡可能不再屬於同一個區域。 |
| `section-exponent` | `1` | section 邊長是 2 的幾次方個區塊。範圍 0 到 8。 |
| `buffer-sections` | `1` | 完整載入的範圍外，保留幾個 section 當緩衝。越小越容易分開。換算後不到 2 個區塊時會自動提高；`precise-borders` 關閉時，下限是 5 個區塊。範圍 1 到 16。 |
| `merge-radius` | `1` | 兩個區域的 section 相距多少以內要合併。範圍 1 到 16。 |
| `release-delay-ticks` | `60` | 區塊離開範圍後，等幾個 tick 才卸下。太短會反覆分合。範圍 0 到 12000。 |
| `precise-borders` | `true` | 區域邊界只看區塊實際屬於誰，旁邊沒有區域的位置不會變成隱形牆，已載入的範圍內傳送都當場完成。關閉時照 Folia 的方式多留幾個區塊。 |
| `early-split` | `true` | 兩邊遠到不會再合併時就分開。關閉時和 Folia 一樣，要多離開一段緩衝的距離才分開。 |
| `park-idle-chunks` | `false` | 實驗中。已載入、但在模擬距離以外的區塊，裡面沒有東西會改變時不影響區域大小，玩家靠得更近也能各自執行；要改變裡面的東西時才恢復。開啟後，存檔的寫入量會增加，玩家移動時也會多用一點 CPU。`precise-borders` 關閉時沒有作用。只在伺服器啟動時讀取。見[設計 4.7](design.zh-TW.md#47-停放閒置的區塊實驗)。 |
| `park-delay-ticks` | `1200` | `park-idle-chunks` 開啟時，區塊進入模擬距離以外的外圈後，等幾個 tick 才停放。太短的話，玩家經過的區塊會一直停放又恢復，多用 CPU。只在伺服器啟動時讀取。範圍 0 到 12000。 |
| `skip-failed-tasks` | `true` | 伺服器排定的工作，或世界更新的某一步（生怪、流體、方塊事件、突襲、終界龍）碰到別的區域時，記錄後只放棄那一件；登入與傳送做到一半時會收拾好，必要時請玩家重新連線；生物、箱子這類方塊與玩家碰到別的區域時保留，下一個 tick 再試。關閉時與 Folia 相同，只適合和 Folia 比較時使用：整台伺服器會停止，或刪除那個生物、清掉箱子的內容、把玩家踢下線。 |
| `early-chunk-tasks` | `true` | 外掛等待區塊載入時，在兩個 tick 之間就處理那個區塊，和 Paper 相同。沒有外掛在等的時候不影響排程。關閉時與 Folia 相同，每個區塊要等大約三個 tick。只在伺服器啟動時讀取。 |
| `tasks-between-ticks` | `true` | 玩家的操作與交給區域的工作，在兩個 tick 之間就處理，不必等到下一個 tick（最久 50 毫秒）。外掛延遲 1 個 tick 的工作，因此可能在實體下一次更新之前就執行。關閉時與 Folia 預設的 `EDF` 排程相同。`threaded-regions.scheduler` 是 `WORK_STEALING` 時本來就這樣做，這一項沒有作用。舊設定檔裡的 `auto` 等於 `true`。只在伺服器啟動時讀取。 |
| `spread-ticks` | `true` | 把各區域執行 tick 的時間錯開。從同一個區域分出來的區域每 50 毫秒會一起開始，互相搶快取與記憶體，每一個都變慢；錯開之後 CPU 用量比較低。正在挪動的區域暫時是 19.9 TPS，不擠了就停在那裡；間隔與每個 tick 做的事都不變。關閉時與 Folia 相同，照原本的時間一起開始。 |
| `wait-for-chunks` | `true` | 結構方塊與拼圖方塊的範圍超出目前的區域時，先載入整個範圍再執行，會晚幾個 tick。關閉時與 Folia 相同，立刻執行，範圍太遠時會失敗。 |

## 執行緒

寫在 `threads` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `use-more-cores` | `true` | `paper-global.yml` 的 `threaded-regions.threads` 是自動（-1）時，用四分之三的核心執行區域。關閉時照 Folia 的方式計算，16 個邏輯核心只開 2 條。 |
| `honor-catchup-ticks` | `true` | `paper-global.yml` 的 `misc.catchup-ticks` 有作用：有設定時，落後的區域會補跑 tick。關閉時與 Folia 相同，那個設定沒有作用，落後的時間一次算完。 |

## 處理器（實驗）

寫在 `cpu` 底下，只在伺服器啟動時讀取。兩項都關閉時，不統計每個區域與執行緒的負載。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `region-placement` | `false` | 重的區域盡量留在同一條執行緒，少重填一次快取；執行緒不夠用時，依上次開始的時間排隊，讓最慢的區域不會越排越後面；全域區域用不到多少時間，由它先執行。執行緒夠用時，到期的區域一樣馬上執行。`paper-global.yml` 的 `threaded-regions.scheduler` 是 `EDF` 或 `AFFINITY` 時有作用，`WORK_STEALING` 時沒有作用。關閉時與 Folia 相同。 |
| `affinity` | `off` | 執行區域的執行緒可以使用哪些核心，只支援 Linux 實體機。`off`：由作業系統安排，與 Folia 相同。`l3`：留在同一組 L3 快取。`core`：各自使用一顆實體核心；同一台機器有其他忙碌的程式，或執行緒比核心多時會變慢。`auto`：有兩組以上的 L3 時用 `l3`，否則不限制。大小核混合的處理器會當成每顆都一樣快，不建議開；ARM 的虛擬機認不出來，請自己關閉。 |

## 區域內的平行計算

寫在 `parallel` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `enabled` | `true` | 把單一區域內的唯讀計算分給閒置的執行緒。 |
| `max-helpers` | `-1` | 輔助執行緒上限。-1 代表依核心數決定。範圍 -1 到 256。 |
| `entity-tracker` | `true` | 平行計算實體追蹤（決定哪些玩家看得到哪些實體）。 |
| `pathfinding` | `true` | 處理實體之前，先平行算好這個 tick 很可能用到的尋路。用到時位置、目標或方塊已經改變就重新計算，所以結果與關閉時相同。 |

## 外掛

寫在 `plugins` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `allow-unsupported` | `true` | 允許載入沒有標示支援區域執行緒的外掛。這些外掛會排隊執行，同一時間只有一個在跑。 |
| `native` | `[]` | 確定支援區域執行緒的外掛名稱，不排隊。填錯會造成資料錯誤。 |
| `queued` | `[]` | 強制排隊的外掛名稱。標示支援卻出問題時使用。 |
| `queue-known` | `auto` | 已經測出標示支援區域執行緒、直接執行時卻會少做事或出錯的外掛，`true` 是自動改成排隊執行，結果和 Paper 相同，啟動時主控台會列出是哪些外掛與原因；寫在 `native` 的外掛不受影響。`false` 是照外掛自己的標示。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `slow-warning-millis` | `50` | 外掛單次執行超過幾毫秒就記錄警告。0 代表不記錄。範圍 0 到 60000。 |
| `partial-searches` | `true` | 標示支援的外掛查詢附近的實體時，範圍碰到別的區域也照常查詢，只是結果不包含那裡的實體，並留下記錄；用「附近沒有」決定要不要生成的外掛可能因此多生成。關閉時和 Folia 一樣丟出例外。 |
| `shared-main-thread` | `true` | 排隊的外掛不論在哪個區域執行，都看到同一條主執行緒，`ThreadLocal` 的內容也共用，和 Paper 相同。關閉時看到的是各區域自己的執行緒，自己記住主執行緒的外掛會出錯。 |
| `legacy-scheduler` | `auto` | 標示支援區域執行緒的外掛也可以使用 `BukkitScheduler`，排進去的同步工作會停住其他區域再執行。關閉時和 Folia 相同，呼叫時丟出例外。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同，外掛準備的替代做法才會照常執行。 |
| `direct-core-calls` | `true` | 排隊的外掛可以在任何地方直接呼叫伺服器核心的方法，例如播放粒子、找最近的玩家、引爆。關閉時和 Folia 相同，不在那個位置的區域裡呼叫會出錯，也只找得到同一個區域的玩家。 |
| `suggest-queued` | `true` | 標示支援區域執行緒的外掛第一次在錯誤的執行緒讀寫世界時，在主控台說明怎麼處理。只影響訊息。 |
| `borrow-regions` | `auto` | 標示支援區域執行緒的外掛在錯誤的執行緒讀寫世界時，暫時停住其他區域讓它做完。第一次這樣做時最多等 50 毫秒，還是輪不到的話，外掛仍會看到例外。之後只有這樣做過的那種排程工作、那個指令、那個事件處理函式或那種生物行為會和排隊的外掛輪流執行，同一個外掛的其他部分不受影響。1 分鐘都沒有再這樣做就恢復；恢復之後又再犯時，這個時間加倍，最多約 17 小時。想完全避免例外，就把外掛加進 `queued`。在自己的區域建立世界，或用 CanvasMC 的 `unloadWorldAsync` 卸載世界，也由這一項決定可不可以。外掛存取或建立世界之後，如果在同一個工作裡又等別的區域或全域執行緒做完某件事，所有區域會一起停到它放棄為止，主控台會說明是哪個外掛；關閉這一項可以避免。關閉時與 Folia 相同，每次都丟出例外。`auto` 平常是 `true`；從 CanvasMC 換過來、而且 `regions.compact` 是 `false` 時是 `false`，和原本相同。 |
| `yield-while-waiting` | `true` | 標示支援區域執行緒的外掛在區域執行緒上停下來等別的區域做完一件事（例如 `CompletableFuture.join`）時，等超過 50 毫秒，而且排隊的外掛或別的區域也在等它，就讓別人先走，做完再繼續。核心做到一半時，那個區域不開放給別人，要存取的人最多等 3 秒，之後收到例外。它在事件裡停著先前存取過的區域時，沒有期限的等待滿 30 秒會收到例外。關閉時兩邊可能互相等待，全伺服器一起停住，直到外掛自己放棄。只在有排隊執行的外掛時才有作用，沒有的話完全不改動外掛的類別。只在載入外掛時讀取。 |
| `paper-teleports` | `true` | 排隊的外掛傳送對象時，細節和 Paper 相同：`teleportAsync` 會讓騎乘中的先下來，載著乘客的玩家不能換世界，已經離線的不觸發事件；玩家因傳送而下來時不會多一次傳送事件；載具被傳送時，每個乘客也各有一次傳送事件；改變旁觀對象時當場移動；睡覺中的玩家不能傳送。玩家在同一個世界傳送到別的區域時，排隊的外掛不會收到離開與加入世界的事件。`teleportAsync` 傳送的當下會停住其他區域。關閉時不停住，但這些情況的結果和 Paper 不同。 |
| `paper-ownership` | `true` | 排隊的外掛輪到自己執行時，用 `isOwnedByCurrentRegion` 或 `isGlobalTickThread` 詢問都會得到「是」，和 Paper 的主執行緒相同；有些外掛得到「否」就不做事。關閉時得到真正的答案，別的區域的玩家與位置是「否」。 |
| `stopping-access` | `true` | 關閉伺服器、停用外掛的時候，標示支援的外掛也和在 Paper 上一樣可以存取所有區域與全域的資料；不論哪一種外掛，停用時要求下一個 tick 執行的工作和 `teleportAsync` 都當場做完。這時所有區域都已經停止，不會有別人同時存取。`allow-unsupported` 是 `false` 時一律與 Folia 相同。關閉時與 Folia 相同，外掛停用時排的工作會被拒絕或不會執行，可能來不及存檔；等待傳送結果的外掛會讓伺服器關不掉。 |
| `async-access` | `true` | 排隊的外掛在自己的執行緒或非同步工作裡，可以像在 Paper 上一樣讀寫實體、讀取方塊與修改世界設定。修改方塊、傳送、上下載具、丟出物品、打開或關閉畫面、加入與移除實體仍會丟出例外。標示支援的外掛用 `BukkitScheduler` 排的非同步工作，以及被排隊外掛的非同步工作呼叫時，也一樣。關閉時與 Folia 相同，全部丟出例外。 |
| `adaptive-queue` | `true` | 主機很忙、執行緒醒得慢時，排隊的外掛先讓醒著的執行緒使用執行權，等得更久才指定給等最久的人，免得每次都在等人醒來。要等多久才指定，會依實際情況從 1 毫秒最多放寬到 30 毫秒。關閉時固定是 1 毫秒。 |
| `folia-brand` | `true` | 外掛詢問伺服器是否和 Folia 相容時回答是，這類外掛才會使用支援多區域的寫法。關閉時不承認，和沿用 Folia 但改了名稱的伺服器相同。 |
| `canvas-api` | `true` | 提供 [CanvasMC 的外掛 API](compatibility.zh-TW.md#canvasmc-的外掛-api)，標示 `canvas-supported: true` 的外掛也算標示支援區域執行緒。標示支援的外掛可以在啟動時與全域排程裡建立世界。排隊的外掛看不到這些類別。關閉時與 Folia 相同，標示不算數，所有外掛都找不到這些類別。 |
| `block-state-snapshots` | `auto` | 外掛用 `getState()` 讀取箱子、告示牌、生怪磚這類方塊時，`true` 是給副本，和 Paper、Folia 相同，外掛改完要呼叫 `update()` 才會生效；`false` 是直接給世界裡的那一個，和 CanvasMC 的預設相同，改了立刻生效。`auto` 是照 CanvasMC 的 `config/canvas-server.yml`，沒有那個檔案時給副本。 |
| `world-metadata` | `true` | 外掛可以在任何執行緒讀寫世界的 metadata。關閉時與 Folia 相同，只有全域區域可以，標示支援 Folia 的外掛在玩家或方塊的事件裡使用會丟出例外；排隊的外掛不受影響。 |
| `default-permissions` | `auto` | 外掛宣告為所有人都有的權限，也登記給一般玩家。關閉時與 Folia 相同，執行中才加入的這類權限只登記給管理員，一般玩家收不到它的子權限。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `block-entity-count` | `true` | 外掛可以查詢世界裡會執行的方塊實體（熔爐、漏斗等）數量，結果是接近的數字。關閉時與 Folia 相同，查詢會丟出例外。 |
| `owned-chunk-callbacks` | `true` | 外掛在別的執行緒用 `getChunkAtAsync` 要區塊時，接在後面的動作（`thenAccept`、`thenApply`、`whenComplete` 等）在擁有那個區塊的執行緒執行。關閉時與 Folia 相同：區塊剛好先載入完成時，動作會在外掛自己的執行緒執行，讀取方塊會失敗。 |
| `sync-task-limit-millis` | `250` | 所有外掛的同步工作（`BukkitScheduler`）在一個 tick 裡合計最多做幾毫秒。超過時，這個 tick 做了 100 件以上的外掛開始落後：剩下的延後到之後的 tick 分批做，好幾個外掛落後時輪流，並在主控台記錄。自己的工作順序不變，不同外掛之間的先後可能改變。新增的工作長期做不完時，延後的件數會一直增加，要調高這個數字。停止伺服器時會先做完，最多 30 秒。0 代表不限制，和 Paper 一樣當場全部做完。範圍 0 到 60000。 |
| `region-turns` | `true` | 外掛的同步工作停住所有區域之後，先讓每個區域各走完一個 tick，再開始下一個全域 tick。讓出的時間不會比停住的久，最多 1 秒。關閉時和 Folia 相同，全域 tick 照自己的時間表開始，外掛很重時玩家可能一直停住。 |
| `merge-recipe-updates` | `true` | 外掛連續加入或移除很多配方時，有人要用才整理，做完再一次送給玩家；同一時間其他區域照樣可以查詢配方。外掛自己寫的配方有問題時，加入的當下收到例外，其他配方不受影響。關閉時與 Folia 相同，每改一個配方就全部重算、重送一次，正在查詢配方的區域可能出錯。 |
| `scoreboard-api` | `true` | 外掛可以建立計分板、目標與隊伍，並替玩家換計分板，和 Paper 相同。關閉時與 Folia 相同，這些呼叫會丟出 `UnsupportedOperationException`：側邊欄、名牌、計分板小遊戲這類外掛沒有作用或無法啟動，排隊執行的外掛也一樣。計分板的指令由 `commands.extra-commands` 決定。 |
| `server-wide-tps` | `true` | 外掛在任何執行緒都能查詢 TPS 與每個 tick 花的時間，不在任何區域時得到整台伺服器的數值，並提供 `/mspt` 指令。關閉時與 Folia 相同，只能查目前所在的區域，在其他執行緒查 TPS 會丟出例外，狀態面板與側邊欄上的 TPS 可能顯示不出來；沒有 `/mspt`。`/tps` 不受影響。 |

## 舊外掛使用的事件

寫在 `events` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `pre-login` | `true` | 玩家登入時觸發舊的 `PlayerPreLoginEvent`。關閉時與 Folia 相同，不觸發；只用這個事件的封鎖名單或白名單外掛會失效，任何人都進得來。 |
| `spawn-location` | `true` | 玩家加入時觸發 `PlayerSpawnLocationEvent`，外掛可以決定出現的位置。關閉時與 Folia 相同，不觸發。 |
| `conversations` | `true` | 外掛可以在聊天欄向玩家提問並讀取回答（Conversation API）。關閉時與 Folia 相同，玩家回答時會出錯。 |
| `sync-chat` | `true` | 玩家聊天時觸發舊的 `PlayerChatEvent` 與 `ChatEvent`。關閉時與 Folia 相同，不觸發；只用這些事件的聊天過濾外掛沒有作用。 |
| `native-plugins` | `auto` | 標示支援區域執行緒的外掛，也收得到 Folia 不觸發的事件：傳送、換世界、重生、傳送門、進服位置、自動存檔、用 `unloadWorldAsync` 卸載世界，以及上面幾項舊事件。關閉時只有排隊執行的外掛收得到。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同，從來沒有執行過的處理函式才不會突然開始執行；這時 `/save-all` 與外掛呼叫 `World.save()` 的 `WorldSaveEvent` 也只通知排隊執行的外掛。原本使用 Folia 的伺服器第一次啟動時會直接寫成 `false`，見[從 Folia 換過來](compatibility.zh-TW.md#從-folia-換過來)。 |
| `check-unheard` | `auto` | 外掛在錯誤的執行緒觸發事件，而且沒有任何外掛監聽它時，`true` 和 Paper、Folia 相同，丟出例外；`false` 和 CanvasMC 相同，當作沒有發生。有外掛監聽時一律丟出例外。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |

## 指令

寫在 `commands` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `teleport-keeps-rotation` | `true` | 傳送指令沒有指定方向時，保留玩家原本的方向；傳送到另一個實體時使用對方的方向，和原版相同。關閉時與 Folia 相同，方向會歸零。 |
| `restart` | `true` | 提供 `/restart` 指令，全部存檔後才執行 `spigot.yml` 的 `restart-script`，並用 `messages.restart` 踢出玩家。關閉時與 Folia 相同，沒有這個指令；外掛呼叫重新啟動時，可能來不及存檔就結束，遺失最近的進度，也可能卡住不結束。 |
| `block-and-proxied-senders` | `true` | 所有外掛都可以用指令方塊或代理的身分執行指令。關閉時只有排隊執行的外掛可以，其他外掛和在 Folia 上一樣收到例外。 |
| `command-blocks` | `auto` | `server.properties` 的 `enable-command-block` 開啟時，指令方塊與指令方塊礦車會執行指令。關閉時與 Folia 相同，指令方塊沒有作用。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `functions` | `auto` | 資料包可以自己執行函式，包括啟動時、每個 tick、進度獎勵、附魔效果與排定的函式。關閉時與 Folia 相同，都不執行；管理員仍可以用 `/function` 執行（需要 `extra-commands`）。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `wait-for-targets` | `auto` | 指令的對象在別的區域時，`true` 是停住所有區域、當場做完，結果和 Paper 相同。`false` 和 CanvasMC 相同，`give`、`effect`、`tp`、`setblock`、`time`、`tag` 這類指令交給對象所在的區域執行，`scoreboard`、`team` 直接修改，前面加上 `execute as`、`execute at`、`execute if entity`、`execute if score` 時也一樣；其他區域不會停下來，但指令結束時對方可能還沒收到。同一個來源連續下的指令，動到同一個地方或同一個對象時仍照輸入順序生效；`@e` 這類選擇器在輸入當下就決定對象，前一個指令剛用 `summon` 召喚的實體可能還選不到，剛用 `tp` 移動的也還在原本的位置，CanvasMC 也是這樣；要保證選得到就用 `true`。`item`、`data`、`function` 這類指令仍要停住所有區域，有區域正在忙時先讓其他區域繼續執行，過一會再試；這時從 RCON 下的指令會先收到空的回應。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `extra-commands` | `true` | 提供 Folia 停用的管理指令：`bossbar`、`clone`、`compute`、`data`、`datapack`、`debug`、`dialog`、`function`、`item`、`loot`、`reload`、`return`、`schedule`、`scoreboard`、`spectate`、`spreadplayers`、`tag`、`team`、`teammsg`、`tick`、`trigger`、`waypoint`、`save-all`。關閉時與 Folia 相同，輸入這些指令會說找不到；指令方塊與資料包的函式也用不到它們，用到的函式會載入失敗。需要 `plugins.allow-unsupported` 開啟，那一項關閉時沒有這些指令。 |

## 計分板

寫在 `scoreboards` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `team-effects` | `true` | 隊伍和原版一樣有作用：同隊的友傷與碰撞、名稱與發光的顏色、看得到隱形的隊友、死亡訊息給誰看，以及 `paper-global.yml` 的 `enable-player-collisions`；玩家登入時會收到整份計分板。關閉時與 Folia 相同，隊伍還在，但伺服器把每個人都當成沒有隊伍；剛登入的玩家看不到已經顯示的側邊欄與隊伍顏色。 |

## 跨區移動

寫在 `handoff` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `enabled` | `true` | 高速移動的實體可以跨過區域邊界。關閉時與 Folia 相同，會停在邊界。 |
| `chunk-loads-per-entity` | `8` | 一個實體每個 tick 最多要求載入幾個區塊。範圍 1 到 1024。 |
| `chunk-loads-per-world` | `64` | 一個世界每個 tick 最多為移動中的實體載入幾個區塊。額度用完時，實體會晚一點到。範圍 1 到 65536。 |
| `max-chunks-per-move` | `1024` | 投射物一個 tick 內最多前進幾個區塊，其餘留到下一個 tick。範圍 16 到 65536。 |

## 傳送

寫在 `travel` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `keep-open-screens` | `auto` | 玩家傳送到同一個世界的其他區域時，`true` 是開著的畫面、游標與合成格的物品都照原版保留。`false` 與 Folia 相同，傳送前一律關閉，不通知外掛與用戶端。`auto` 平常是 `true`；從 CanvasMC 換過來時照它的做法，傳送到還沒載入的遠處之前關閉，並通知外掛與用戶端。 |
| `paper-respawn` | `auto` | 玩家死亡後重生、看完終界片尾回到主世界時和 Paper 相同：外掛給的飛行能力會重設，滲漿、織網等死亡時的效果會發生，沒有打開畫面就不會觸發關閉畫面的事件。關閉時與 Folia 相同，保留飛行能力、沒有這些效果，並多一次關閉事件。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `loading-screen` | `auto` | `true` 是玩家傳送到遠處或別的世界時，一離開原地就顯示載入畫面，到達後才消失；傳到附近已經載入的地方不會顯示。`false` 和 Paper、Folia 相同，等目的地準備好才換過去，傳到同一個世界的遠處時沒有載入畫面。`auto` 是照 CanvasMC 的 `display-world-load-screen-for-cross-region-transfers`，沒有它的設定檔時是 `false`。 |
| `keep-velocity` | `true` | 外掛用 `teleportAsync` 傳送玩家或實體，並指定保留速度時，抵達後照原本的速度繼續移動，和 Paper 相同。關閉時與 Folia 相同，不理會這個指定，抵達後一律停下來；彈射板、傳送門這類外掛會少了衝出去的效果。只影響 `teleportAsync`。 |
| `align-shulkers` | `true` | 界伏蚌傳送到別的世界時對齊方塊的中央，和原版相同。關閉時與 Folia 相同，停在指定的座標。 |
| `after-events` | `true` | 標示支援區域執行緒的外掛在事件裡用 `teleportAsync` 把玩家以外的實體傳到別的區域或世界時，等這個動作做完，下一個 tick 再傳送，和 Paper 相同。排在牠身上、還沒做完的工作等抵達再執行。關閉時與 Folia 相同，當場移走，物品可能複製或遺失：羊毛剪下來，傳走的羊卻還有毛。 |
| `remove-far-hooks` | `true` | 浮標勾到的玩家或實體傳送到同一個世界的其他區域時，浮標消失，和 Paper 相同。關閉時與 Folia 相同，浮標脫鉤掉下來。 |
| `record-nether-entry` | `true` | 用指令、外掛等方式從主世界傳送到地獄時，也記下進入的位置，回到主世界時可以完成「曲速泡泡」進度，和 Paper 相同。關閉時與 Folia 相同，只有走傳送門才記。 |

## 世界

寫在 `worlds` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `runtime-changes` | `true` | 外掛可以在伺服器執行中建立與卸載世界。期間所有區域會停住。關閉時與 Folia 相同，外掛會收到 `UnsupportedOperationException`。 |
| `stop-to-create` | `auto` | 標示支援區域執行緒的外掛建立世界時，`true` 是停住所有區域，外掛接著可以直接使用新的世界；`false` 和 CanvasMC 相同，只有全域執行緒在做，其他區域照常執行，外掛要把工作交給新世界的區域。有外掛需要排隊執行時一律停住。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |

## 時間

寫在 `time` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `clocks-catch-up` | `true` | 伺服器落後時，日夜時鐘和遊戲時間補上相同的刻數。關閉時與 Folia 相同，日夜會越來越慢；流浪商人這類以整個世界計時的生物也會跟著變慢。 |

## 大量生物

寫在 `entities` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `section-boxes` | `true` | 查詢範圍內的實體時，先用連續存放的碰撞範圍排除碰不到的。結果與關閉時相同。 |
| `sensor-sort` | `true` | 生物感測附近的實體時，每個實體只算一次距離再排序。結果與關閉時相同。 |
| `target-search` | `true` | 生物找攻擊目標時，只對可能改變結果的對象檢查視線。結果與關閉時相同，只有一種例外：生物因為附近的玩家離開、換世界，或自己被外掛移走而暫停活動時，會沿用先前的視線結果，直到它再次查看那個對象；這段時間中間的方塊改變了，結果可能不同。 |
| `brain-steps` | `true` | 村民這類生物每個 tick 會嘗試幾十種行為，先用記憶的有無排除不可能開始的。結果與關閉時相同。 |
| `poi-search` | `true` | 村民搜尋床、工作站與鐘時，用固定大小的表記錄找過的範圍。結果與關閉時相同。 |

## 省下多餘的計算

寫在 `performance` 底下。結果都和原版相同，只是不做用不到的計算。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `mob-counts` | `true` | 計算自然生成的數量時，只有可能有生成成本的種類才查所在的生態域，這些種類每個世界只找一次。關閉時與 Folia 相同，每個區域每個 tick 都重找，每一隻都查。 |
| `harmless-blocks` | `true` | 實體經過的方塊全部不會影響實體時，不再逐格檢查。火、壓力板、傳送門與液體這類方塊，以及玩家，仍照常檢查。關閉時與 Folia 相同，每個實體每個 tick 都逐格檢查。 |
| `health-lookup` | `true` | 生物自己記住目前的生命值，判斷牠是否活著時直接看。關閉時與 Folia 相同，每次都從同步給玩家的資料裡查。有外掛用反射直接改同步資料裡的生命值，或換掉整份同步資料時，請關閉。 |
| `data-lookup` | `true` | 外掛查詢實體、區塊或物品上的自訂資料（PersistentDataContainer）時，先看這份資料有沒有可能存在，不可能就不查表。關閉時與 Folia 相同，每次都查。 |
| `entity-lists` | `true` | 外掛列出整個世界的實體時（例如 `World.getEntities()`），先把每個實體要看的資料讀過一遍，減少等記憶體的時間。關閉時與 Folia 相同，逐個讀取。 |
| `biome-lookup` | `true` | 查生態域時直接使用已經完整載入的區塊。區塊正要卸載的那一小段時間，原版會重新計算，這裡仍用區塊裡存的。關閉時與 Folia 相同，每次都從區塊的載入狀態開始查。 |
| `block-effects` | `true` | 實體碰到的方塊沒有任何效果時，不整理效果的清單。關閉時與 Folia 相同，每次都整理。 |
| `text-conversion` | `true` | 外掛的文字（Adventure）和原版的文字互相轉換時，純文字、翻譯鍵、顏色與粗體這類常見的內容直接對應。有點擊、滑鼠停留或翻譯參數的，仍照原本的方式轉換。關閉時與 Folia 相同，每次都先編碼成通用的格式再解讀一次。 |

## 記憶體

寫在 `memory` 底下。

這些項目不影響遊戲行為與存檔內容。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `shared-advancements` | `true` | 進度與配方的觸發條件由所有玩家共用，用到時才替玩家建立自己的進度。關閉時與 Folia 相同，每位玩家登入時各自建立一份。 |
| `compact-sections` | `true` | 區塊裡只有少數幾種方塊的 section 不建立用不到的對照表，沒有內容的共用一份。關閉時與 Folia 相同。 |
| `lazy-random-tick-index` | `true` | section 裡第一次有會隨機更新的方塊時才建立索引。關閉時與 Folia 相同，載入時就建立。 |
| `skip-unread-ranges` | `true` | 不登記伺服器沒有讀取的三種玩家範圍。只有直接讀取核心內部類別的外掛可能需要關閉；關閉時與 Folia 相同。 |
| `track-offline-players` | `true` | 記錄離線後仍留在記憶體裡的玩家，用 `/lightcone offline` 查看，可以找出沒有釋放玩家的外掛。只記名稱與時間，不會延長玩家物件留在記憶體的時間。 |
| `lazy-containers` | `true` | 區塊載入時，箱子、木桶與界伏盒的物品先壓縮保留，第一次有人用到才解析，存檔內容不變。關閉時與 Folia 相同，載入時就解析。 |
| `release-retired-tasks` | `true` | 實體消失後，外掛先前排在它身上的工作不會再執行，通知外掛之後就放掉。關閉時與 Folia 相同，外掛還留著這個實體時，工作也一起留在記憶體裡。 |
| `release-client-borders` | `true` | 外掛用 `Player.setWorldBorder` 替玩家設定邊界時，玩家離開後不再記著他；從離線的玩家物件仍讀得到邊界。關閉時與 Folia 相同，外掛一直使用同一個邊界時，離開的玩家會留在記憶體裡。 |
| `heap-advice` | `true` | 在 Linux 上使用 ZGC，而且 `-Xms` 小於 `-Xmx` 時，啟動時在日誌提醒一行。原因見下方說明。關閉時不提醒。 |

在 Linux 上使用 ZGC 時，建議把 `-Xms` 設成和 `-Xmx` 一樣。兩者不同時，Java 會在伺服器執行中陸續向作業系統要記憶體。這時如果有效能取樣工具（例如 spark 的背景取樣）一直打斷執行緒，而且好幾條執行緒同時在要記憶體，Java 可能誤以為記憶體不夠，把堆積上限調低，直到重開才會恢復。GC 紀錄會出現 `Forced to lower max Java heap size`。設成一樣之後，記憶體在啟動時就全部拿好，不會遇到這個問題；代價是啟動變慢，在我們的測試機上每 10 GB 約多 3 秒。

## 連線

寫在 `connections` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `honor-player-shuffle` | `true` | `spigot.yml` 的 `settings.player-shuffle` 有作用，依設定的間隔打亂處理玩家的順序。關閉時與 Folia 相同，每個 tick 都打亂。 |
| `joins-per-tick` | `true` | `paper-global.yml` 的 `misc.max-joins-per-tick` 是每個 tick 可以登入幾人，和 Paper 相同。關閉時與 Folia 相同，變成同時登入中的人數上限，停在資源包畫面的玩家會擋住其他人。 |
| `reset-position-on-join` | `true` | 玩家剛進服時，從伺服器放他的位置開始檢查移動。關閉時與 Folia 相同，連線很快的玩家，第一步可能被判成移動太快而拉回原位，主控台會出現 `moved too quickly`。 |
| `vanilla-player-limit` | `true` | `server.properties` 的 `max-players` 和原版一樣計算：玩家要進入世界時才占一個名額，每人算一次。關閉時與 Folia 相同，登入途中也占名額，進入世界之前還會把自己再算一次，所以最後一個名額進不去，好幾個人同時登入時可能全部被擋下。 |

## 網路

寫在 `network` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `lenient-keepalive` | `auto` | 伺服器每秒向用戶端確認一次連線。`true` 是寬鬆的做法：回應的順序不對、重複或晚到都不斷線，連續 30 次（平常是 30 秒）都沒有有效的回應才斷線，適合網路不穩的玩家。玩家所在的區域落後時，送出的次數也跟著變少，不會算在玩家頭上。`false` 和 Paper、Folia 相同，順序不對或認不得的回應會立刻斷線。`auto` 是照 CanvasMC 的 `networking.purpur-alternative-keepalive`，沒有它的設定檔時是 `false`。 |
| `filter-velocity` | `auto` | `true` 是定期同步實體時，只有掉落物、終界之眼、魷魚、界伏蚌飛彈與終界龍還會單獨送出速度，流量比較少。其他實體的位置照常同步，擊退、火球與剛出現時的速度也照送。`false` 和 Paper、Folia 相同，每種實體的速度都送。`auto` 是照 CanvasMC 的 `networking.filter-velocity-packet`，沒有它的設定檔時是 `false`。 |

## 伺服器管理協定

寫在 `management-server` 底下。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `run-requests` | `true` | 執行伺服器管理協定（`server.properties` 的 `management-server-enabled`）收到的請求。關閉時與 Folia 相同，幾乎所有請求都會失敗。 |

## 避免停機

寫在 `crash-protection` 底下。

**關閉任何一項，都會恢復整台伺服器停止的情況。** 只有要和 Folia 比較時才需要關閉。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `players-moved-while-tracked` | `true` | 外掛在玩家開始看見某個實體的事件裡把玩家傳走時，伺服器照常執行。關閉時與 Folia 相同，整台伺服器可能因此停止。 |
| `players-leaving-while-tracked` | `true` | 外掛在同一個事件裡把玩家或實體傳到別的區域後，不再送出那個實體。關閉時與 Folia 相同，玩家畫面上會留下已經不在的實體；實體是裝著地圖的展示框時，整台伺服器會停止。 |
| `misplaced-entities` | `true` | 實體的座標因為錯誤而指到別的區域時，拉回它所在的區塊並留下紀錄；區域分開時找不到某項資料屬於哪一邊，就交給其中一個新的區域。關閉時與 Folia 相同，只適合和 Folia 比較時使用：這個實體下一次移動，或找不到歸屬時，整台伺服器會停止。要完全相同，`finish-region-changes` 也要關閉。 |
| `delay-teleports` | `true` | 實體正要加入世界、正要換區塊，或玩家還在加入途中時，外掛的傳送延後一個 tick。關閉時與 Folia 相同，整台伺服器會停止。 |
| `verify-arrivals` | `true` | 玩家或實體傳送抵達時核對座標與載具，被改掉就改回來；玩家離開後，原本的區域才發生的錯誤只留下紀錄。關閉時與 Folia 相同，這些情況會讓整台伺服器停止，或把玩家踢下線。 |
| `reject-foreign-moves` | `true` | 外掛直接改變別的區域的實體，或正在傳送、重生、登入的玩家與實體的位置時，位置維持不變，並在主控台寫出是哪個外掛；Folia 會丟出例外的情況仍會丟出相同的例外。關閉時與 Folia 相同，座標會先被改掉，實體抵達時可能讓整台伺服器停止。 |
| `finish-region-changes` | `true` | 區域合併或分割時，有資料搬移失敗，或區域的登記對不起來時，記錄錯誤並把其他資料搬完。關閉時與 Folia 相同，新的區域會沒有登記，當下或之後附近的區塊載入時，整台伺服器會停止。 |
| `keep-core-parts` | `true` | 外掛把伺服器的排程器換成自己的時，核心仍使用原本的，外掛拿到的是它換上去的。關閉時核心也會用外掛換上去的，類別不同時整台伺服器會停止，而且可能來不及存檔。 |
| `prepare-classes` | `true` | 啟動時先準備好事件與處理錯誤時才會用到的程式，大約多花 0.3 秒。外掛無限呼叫自己時，堆疊可能正好在第一次用到它們時用完，之後就永遠不能再用。關閉時與 Folia 相同，發生過這種情況之後，生物出錯或水往下流這類事情就會讓整台伺服器停止。 |
| `stop-endless-events` | `true` | 外掛在事件裡做的事又觸發事件，一直重複的話會把堆疊用完。剩下的堆疊不多時就不再往下通知外掛，並記錄是哪個事件與外掛。關閉時與 Folia 相同，會執行到堆疊用完；剛好停在伺服器改到一半的地方時，整台伺服器會停止。 |
| `reserve-stack` | `true` | 載入區塊、改方塊、加入或移除實體、傳送實體、實體換到另一個區塊、更新玩家看得到哪些實體，以及排入區域的工作之前，先確認剩下的堆疊夠不夠。外掛無限呼叫自己而不夠時不開始做，直接對外掛丟出 `StackOverflowError`。關閉時與 Folia 相同，做到一半才用完時，整台伺服器可能停住或停止，正在傳送的實體可能消失，那個區域的紅石與水流也可能不再執行。 |
| `finish-disconnects` | `true` | 玩家離線、伺服器存檔或關閉時，其中一步失敗只留下紀錄，其他步驟照常做完：玩家會離開世界，資料會存檔，伺服器會關閉。關閉時與 Folia 相同，後面的步驟都不做，只適合和 Folia 比較時使用：整台伺服器可能停止，同一個玩家再也登入不了，背包、載具或世界資料可能沒有存到，關閉伺服器也可能停在一半。 |
| `redo-teleport-confirmations` | `true` | 玩家的用戶端確認傳送時，目的地剛好分到別的區域，就再傳送一次到同一個位置。關閉時與 Folia 相同，玩家會被踢下線，理由是收到無效的移動封包；只適合和 Folia 比較時使用。 |

## 存檔

寫在 `saving` 底下。

**除了 `fast-shutdown`，關閉任何一項都可能遺失資料。** 只有要和 Folia 比較時才需要關閉。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `autosave-shared-data` | `true` | 依 `bukkit.yml` 的 `ticks-per.autosave`，定期儲存計分板、天氣、時間、突襲、龍戰這類整個世界共用的資料。關閉時與 Folia 相同，只定期儲存地圖，其他等到正常關機才存；伺服器當機會退回上次開機時的內容。 |
| `protect-shared-data` | `true` | 共用資料的檔案讀不出來時，先備份再寫入新的內容；寫入失敗時下次再試。關閉時與 Folia 相同，讀不出來的檔案會直接被蓋掉，資料找不回來；某次寫入失敗後可能不再存檔。 |
| `protect-player-data` | `true` | 玩家的資料檔讀不出來時拒絕登入，檔案保持原樣；進度與統計讀不出來時先備份。關閉時與 Folia 相同，會當成新玩家登入，離線時用空的背包蓋掉原本的資料。 |
| `load-without-lock` | `true` | 第一次讀取共用資料時，外掛可以同時讀取別的資料。關閉時與 Folia 相同，這種外掛會遇到 Recursive update 例外，或讓伺服器卡住。 |
| `fast-shutdown` | `true` | 停止伺服器時，等所有區域都停住，就用全部的核心壓縮區塊，並同時等待全部的檔案寫入硬碟。存檔內容不受影響。停用這項設定時與 Folia 相同，依 `paper-global.yml` 的執行緒數壓縮，檔案一次等一個，玩家很分散時會停很久。 |
| `players-first-on-shutdown` | `true` | 停止伺服器時先存玩家再存區塊，和 Paper 相同。區塊還沒存完就被面板強制結束時，玩家的背包與位置已經存好；這時背包會比世界新，物品可能多一份或少一份。停用這項設定時與 Folia 相同，玩家最後才存，強制結束時可能全部沒有存到。 |
| `save-all-by-region` | `true` | `/save-all` 由各區域在自己的 tick 存檔，其他區域照常執行，全部存完才顯示完成；RCON 也會等到存完才回覆。關閉時所有區域都停下來，由一條執行緒依序存完，載入的區塊越多停越久。排隊執行的外掛代為執行這個指令時一律停下來，當場存完。Folia 沒有這個指令。 |
| `background-player-data` | `true` | 玩家離線或自動存檔時，玩家資料、統計與進度在背景寫入硬碟，區域不必等。登入前會先等同一位玩家的檔案寫完；外掛呼叫 `saveData`、`savePlayers`，以及 `/save-all` 與關閉伺服器，都會等到寫完；有外掛監聽 `PlayerSaveEvent` 時，區域會先等檔案寫完才觸發事件。不透過伺服器、自己直接開啟玩家檔案的外掛，在玩家離線後的短時間內可能讀到上一次的存檔。伺服器被強制結束或主機當機時，還沒寫完的存檔會遺失，保留上一次的內容。關閉時與 Folia 相同，由區域執行緒寫入，硬碟忙的時候整個區域會停住。 |
| `protect-chunk-data` | `true` | 區塊的地形、實體或興趣點讀不出來時，硬碟上的資料保持原樣，那個區塊暫時不存檔，並在主控台寫出檔案與位置。關閉時與 Folia 相同，當成沒有資料：地形重新生成，生物與箱子不見，存檔時蓋掉原本的內容，再也救不回來。只適合和 Folia 比較時使用。 |

## 從 CanvasMC 換過來

寫在 `compat` 底下。沒有 CanvasMC 的檔案時，這些設定都沒有作用。怎麼換見[相容性](compatibility.zh-TW.md#從-canvasmc-換過來)。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `canvas-config` | `true` | 資料夾裡有 CanvasMC 的 `config/canvas-server.yml` 時，當成從 CanvasMC 換過來：設為 `auto` 的項目照它的設定與做法，外掛才會和原本一樣運作。啟動時主控台會列出照它做法的項目，想改成原版或 Paper 的做法，就把那一項寫成 `true`。只讀取，不會改動那個檔案。換過來會少掉的功能會在啟動時逐項列在主控台；木桶或終界箱設成超過 3 列時會停止啟動，避免多出來的物品消失；檔案存在但讀不到時也會停止，因為看不出有沒有超過。關閉時完全不看。 |
| `canvas-data` | `true` | 從 CanvasMC 換過來時，保留它存在世界資料夾裡的資料，換回去時才讀得到。離線玩家還在飛的終界珍珠會在登入時讀進來，之後和原版一樣存在玩家的存檔；每個世界的視距與模擬距離會照著用，並原樣留著；`spigot.yml` 有指定數字的世界照 `spigot.yml`。關閉時不讀也不寫這些資料，換回 CanvasMC 時，每個世界的出生點與難度會被它重設。 |

## 分世界的設定

這些項目寫在 `world-settings` 底下。`default` 是所有世界的預設值；要讓某個世界不同時，加上它的名稱，只寫要改的項目：

```yaml
world-settings:
  default:
    locator-bar: true
  minecraft:the_nether:
    locator-bar: false
```

名稱可以是完整的鍵（例如 `minecraft:the_nether`），也可以是 Bukkit 的世界名稱（例如 `world_nether`）；兩個都有時，以完整的鍵為準。外掛在執行中建立的世界也使用這些設定。

| 鍵 | 預設 | 說明 |
| --- | --- | --- |
| `special-mobs-per-world` | `auto` | 流浪商人、掠奪者巡邏隊、夜魅、貓與殭屍圍村以整個世界計時，和原版相同。關閉時每個區域各自計時，玩家越分散，出現得越頻繁，流浪商人的機率也不會存檔。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `ender-pearls-follow-owner` | `true` | 玩家登出時，還在飛的終界珍珠跟著他存檔，下次登入再繼續飛，和原版相同。關閉時珍珠留在世界裡。 |
| `end-credits` | `true` | 玩家第一次從終界的出口離開時播放片尾，和原版相同。關閉時直接回到重生點。片尾只在原版的終界播放，所以只有 `minecraft:the_end` 的值有作用。 |
| `stay-when-no-nether-portal` | `true` | 另一邊沒有地獄門，也找不到地方建新的門時，留在原地；旁觀者只能使用已經有的門。和原版相同。關閉時會直接送到目的地的座標，可能卡在方塊裡；旁觀者也會建出新的門。 |
| `bonus-chest` | `true` | 使用 `--bonusChest` 建立世界時放置獎勵箱。關閉時這個參數沒有作用。 |
| `respawn-anchor-uses-charge` | `true` | 在重生錨重生時用掉一格電量，和原版相同。關閉時電量不會減少，重生錨可以無限使用。 |
| `vanilla-respawn-search` | `auto` | 沒有床或重生錨時，依原版的順序尋找安全的重生位置，並使用指令設定的重生世界。關閉時在範圍內隨機選擇位置，一律重生在主世界。要不要使用重生世界，看的是主世界的這個設定。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `locator-bar` | `true` | 顯示定位列。關閉時不論遊戲規則怎麼設定，都看不到任何人。 |
| `end-gateway-first-use` | `true` | 第一次使用的終界折躍門找到出口後，馬上送走等在門裡的玩家與實體，並記住出口。關閉時第一次只尋找出口，要離開再碰一次才會傳送；落點也會高半格。 |
| `end-gateway-holds-pearls` | `true` | 折躍門第一次尋找出口時，丟進去的終界珍珠停在門裡等待。關閉時珍珠會直接飛走。需要同時開啟 `end-gateway-first-use`。 |
| `instant-ender-pearls` | `true` | 終界珍珠命中的當下就傳送玩家，和平難度不生成終界蟎，和原版相同。關閉時一律晚一個遊戲刻才傳送。 |
| `instant-pet-teleports` | `true` | 寵物追上主人時當下就傳送，和原版相同。關閉時一律晚一個遊戲刻。 |
| `mob-cap-whole-world` | `auto` | Paper 的 `per-player-mob-spawns` 關閉時，生怪上限以整個世界計算，和原版相同。關閉時每個區域各有一份上限，怪物總數會隨區域數量增加。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `mob-cap-full-range` | `auto` | Paper 的 `per-player-mob-spawns` 開啟時，每位玩家的生怪上限計入 128 格內的生物，旁觀者不算，區塊每個 tick 以隨機的順序生怪，和原版相同。關閉時與 Paper、Folia 相同，只計入 `simulation-distance` 以內的；距離設得比 8 小時，走到外面停住的生物不算數，相鄰的玩家也各有一份上限，總數會超過原版。`auto` 平常是 `true`；從 CanvasMC 換過來時用它的算法，計入 8 個區塊內的生物，名額只看 `simulation-distance` 以內的玩家，怪物的數量和原本相同。 |
| `mob-despawn-whole-world` | `auto` | 怪物要不要消失，看的是整個世界最近的玩家，和原版相同。關閉時，附近沒有玩家的區域裡，怪物永遠不會消失。`auto` 平常是 `true`；從 CanvasMC 換過來時是 `false`，和原本相同。 |
| `spawners-see-all-players` | `true` | 啟動範圍超過 32 格的生怪磚看得到其他區域的玩家。關閉時只看得到同一個區域的玩家。 |
| `redstone-across-regions` | `true` | 紅石、鐵軌、絆線與其他方塊更新走到區域邊緣或還沒載入的位置時，交給隔壁處理，不會遺失。關閉時直接丟棄，紅石機器可能卡住。 |
| `credit-players-in-other-regions` | `true` | 三叉戟或箭的主人已經走到別的區域時，三叉戟照樣飛回主人手上，擊殺數、分數與進度也照算。關閉時三叉戟不會回來，別人撿得走，擊殺不計。 |
| `dragon-fight-across-regions` | `true` | 終界龍死在離祭壇很遠的地方時，出口與折躍門由祭壇所在的區域產生。關閉時會出現例外，伺服器可能停止；`regions.compact` 開啟時更容易發生。 |
| `leash-across-regions` | `true` | 牽著動物的玩家已經在別的區域時，拴繩當下斷開並掉落，和原版距離太遠時相同。關閉時會多等 5 秒。 |
| `bees-remember-flowers` | `true` | 蜜蜂離花或蜂巢太遠時只是暫時不去，被帶回來後還記得位置，和原版相同。關閉時會直接忘記。 |
| `spectator-camera-follows` | `true` | 旁觀的對象傳送到很遠的地方時，鏡頭留在他身上並跟過去。關閉時會先切回自己，再跳到新的位置。 |
| `keep-block-tick-priority` | `true` | 兩個區域合併時，保留中繼器與比較器等方塊的執行順序。關閉時順序會改變，紅石機器的結果可能不同。 |
| `keep-block-tick-save-time` | `true` | 兩個區域合併時，一併調整方塊排程的存檔時間。關閉時，自動存檔可能漏掉剛合併的區塊裡還沒執行的方塊排程。 |
| `keep-idle-player-spawn-range` | `true` | 區域合併或分開後，沒有移動的玩家周圍仍然計入生怪範圍。關閉時，掛機玩家周圍生成的怪物會變少，直到他移動為止。 |
| `retry-interactions-at-borders` | `true` | 玩家在區域邊緣挖掘、放置或使用方塊，而那裡暫時還不歸他所在的區域時，等兩個區域合併後自動完成，和原版的結果相同。只有兩個區域正要合併的那一兩個 tick 才會發生，平常很少遇到。關閉時直接拒絕，方塊會彈回原樣，要再點一次。`regions.compact` 開啟時檢查的範圍比 Folia 小，所以比較少被拒絕；要和 Folia 完全相同，兩項都要關閉。 |
| `keep-periodic-timing` | `true` | 日光感測器、烽火台、海靈核心、伏聆振測器、試煉生怪磚、寶庫這類每隔固定時間動作一次的東西，在區域合併或分開後照原本的節奏繼續，和原版相同。關閉時改看所在區域或世界的時間，合併的那一刻可能提早、延後或漏掉一次；伏聆振測器會晚一個遊戲刻。建立世界時決定，之後不變。 |
| `keep-tick-order` | `true` | 區域合併或分開後，實體、漏斗這類方塊實體照原本的先後執行，紅石火把的燒毀也照原本的時間計算，和一直在同一個區域時相同。關閉時，合併進來的一律排在最後面，跨越兩區的紅石與漏斗機器結果可能不同，火把可能提早燒毀。建立世界時決定，之後不變。 |
