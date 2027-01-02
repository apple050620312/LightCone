# 外掛相容性

[<kbd>English</kbd>](compatibility.md) <kbd><b>繁體中文</b></kbd>

沒有標示支援區域執行緒的 Paper 外掛不用修改就能載入。這些外掛輪流執行，同一時間只有一個外掛的程式碼在跑，做法見[設計第 8 節](design.zh-TW.md#8-外掛相容層)。

是否相容，是把同一個外掛放到 LightCone 與 Paper 26.3 上各跑一次，再比對結果。下面的數字只代表測過的動作，外掛大部分的功能還沒有測過。

## 六類外掛

目標是下面六類都能用。

| 種類 | 目前 | 怎麼執行 |
| --- | --- | --- |
| Bukkit 外掛 | 可以用 | 輪流執行 |
| Paper 外掛 | 可以用 | 輪流執行 |
| 也支援 Folia 的外掛 | 可以用 | 直接在各個區域執行，少數[預設排隊](#自動改成排隊的外掛) |
| 專門寫給 Folia 的外掛 | 可以用，[實際操作過 56 個](#專門寫給-folia-的外掛) | 直接在各個區域執行 |
| 也支援 CanvasMC 的外掛 | 可以用 | 直接在各個區域執行 |
| 專門寫給 CanvasMC 的外掛 | 可以用，[實際操作過 5 個](#canvasmc-的外掛-api) | 直接在各個區域執行 |

下面的測試是和 Paper 比對。測過的公開外掛裡，約三分之一標示支援 Folia。

## 專門寫給 Folia 的外掛

我們找到 76 個只標示支援 Folia 的公開外掛，放到 Folia 26.3 與 LightCone 上。Folia 能啟用 58 個，這 58 個 LightCone 也都能；其餘多半少了必要的外掛或資料庫。

實際操作了 56 個：4 名假玩家分別在相距 4,000 格的四個區域，挖方塊、放方塊、打怪、互打、死亡、睡覺，再執行外掛的指令與選單，和 Folia 的結果比對。兩邊都全部跑完，沒有停機。除了時間先後與隨機造成的差別，剩下的都來自刻意的不同：

- 傳送、傳送門與重生的事件，Folia 不觸發，LightCone 會。例如戰鬥中禁止傳送、死亡後隨機重生這類功能，在 Folia 上沒有作用，在 LightCone 上有。原本就使用 Folia 的伺服器，預設照 Folia 不觸發，見[從 Folia 換過來](#從-folia-換過來)。
- 重生位置照原版尋找。
- 有些外掛在 Folia 上會因為執行緒檢查而出錯，同樣的操作在 LightCone 上可以完成。

## CanvasMC 的外掛 API

`plugins.canvas-api` 打開時（預設），LightCone 提供 CanvasMC 自己的外掛 API，標示 `canvas-supported: true` 的外掛直接在各個區域執行。提供的內容：

- 傳送、傳送門、重生、終界片尾、玩家存檔與卸載世界的事件，可以取消或修改的項目和 CanvasMC 相同。
- 查詢與調整單一區域的 tick 速率，暫停或衝刺一個區域，以及讓外掛在每個區域存放自己的資料。
- 不必先停住自己就能卸載世界、在關閉伺服器時照位置安排收尾、查詢離線玩家的重生點。

`simd` 裡加速地圖顏色轉換的類別沒有提供。它們需要另外加啟動參數，我們也沒有找到公開外掛使用。

我們把 5 個公開外掛放到 CanvasMC 26.3-1063 與 LightCone 上，做同樣的操作再比對：

| 外掛 | 操作 | 結果 |
| --- | --- | --- |
| Skyllia（搭配 WorldEdit） | 建島、設定並傳送到首頁與傳送點、在島上死亡重生、改生態域、去地獄的島、刪島後再建一座 | 相同 |
| TelentityX | 騎馬、頂著或牽著動物、帶著狼時，傳送到遠處與另一個世界 | 相同 |
| TownyFlight（搭配 Towny） | 在自己的城鎮飛行，離開城鎮、換世界、死亡重生、刪除城鎮 | 相同 |
| PetalAntiFreecam（搭配 packetevents） | 在隱藏方塊的高度上下、遠處與另一個世界之間傳送，重新載入設定 | 相同 |
| CanvasRespawnFix（搭配 EssentialsX） | 死亡後重生到 EssentialsX 設定的重生點 | LightCone 可以用；CanvasMC 不載入 EssentialsX，無法比較 |

和 CanvasMC 不同、外掛可能會遇到的地方：

- 只懂 Paper 的外掛也會收到同一次傳送、傳送門或重生的 Paper 事件。同時監聽兩種事件的外掛只收到 CanvasMC 的，不會通知兩次。
- 事件處理函式裡可以再傳送同一個對象，CanvasMC 會丟出例外。
- 重生後的事件給實際重生的位置，抵達後的事件給傳送前的朝向。CanvasMC 給的是修改前的位置與傳送後的朝向。
- 用重生錨重生時，如果外掛改了重生位置，會退回重生錨的電量。
- 卸載世界時所有區域會短暫停住。不要在區域執行緒裡等全域執行緒建立或卸載世界，兩邊會互相等待。LightCone 通常在一秒左右放棄並說明原因；如果同時有輪流執行的外掛一直存取別的區域，就會等到外掛自己設的時限，這段期間其他區域也停住。
- 區域的 tick 速率最低是 1，CanvasMC 可以到 0.01。
- 同一個來源連續下的指令，動到同一個地方或同一個對象時照輸入順序生效；主控台和 `Bukkit.createCommandSender` 建立的傳送者算同一個來源。在 CanvasMC 上，先 `fill` 再用 `setblock` 或 `clone`，後面的指令可能先做。

## 從 CanvasMC 換過來

換掉 jar 就能繼續用原本的資料夾，不必轉換世界與玩家資料。CanvasMC 的設定檔只會讀取，不會改寫。換之前先停止伺服器並備份。

- 標示支援區域執行緒的外掛，在 CanvasMC 上收不到 Paper 的傳送、換世界、重生與傳送門事件，指令方塊與資料包函式也沒有作用。換過來之後預設照舊，外掛裡從來沒有執行過的部分才不會突然開始執行。
- 死亡後一律在主世界重生並保留飛行能力，傳送到遠處時關閉開著的畫面，傳送之前也先關掉別人正在看的物品欄，都和原本相同。
- 區域的大小和 CanvasMC 相同（`regions.compact`）。標示支援區域執行緒的外掛直接讀寫別的區域時，也和原本一樣丟出例外（`plugins.borrow-regions`）。
- 主控台或外掛代發的指令，例如給玩家物品、傳送玩家、修改計分板，不會停住其他區域（`commands.wait-for-targets`）。標示支援區域執行緒的外掛呼叫 `BukkitScheduler` 時丟出例外（`plugins.legacy-scheduler`）；在錯誤的執行緒觸發沒有外掛監聽的事件時，當作沒有發生（`events.check-unheard`）。這些也和原本相同。
- 外掛在執行中建立世界時，其他區域照常執行，和原本相同（`worlds.stop-to-create`）。裝了需要排隊執行的外掛之後，建立世界期間會停住所有區域。
- 流浪商人這類特殊生物出現的頻率、生怪上限與怪物消失的範圍，和原本一樣以每個區域計算（`world-settings` 的 `special-mobs-per-world`、`mob-cap-whole-world`、`mob-despawn-whole-world`）。每位玩家的生怪上限也用 CanvasMC 的算法（`mob-cap-full-range`）。
- 以上這些在[設定說明](configuration.zh-TW.md)裡是 `auto`，啟動時主控台會列出來。想改用原版或 Paper 的做法，就把那一項寫成 `true`。用較早的 LightCone 開過的資料夾，設定檔裡已經寫了 `true`，會當成自己選的，啟動時也會列出來；要和 CanvasMC 相同，請改成 `auto`。
- 確認外掛都正常之後，可以把 `regions.compact` 寫成 `true`，換成 LightCone 比較小的區域，散開的玩家更容易分到不同的核心。在 CanvasMC 屬於同一個區域的兩處可能因此分開；外掛直接讀寫另一邊時，會暫時停住其他區域讓它做完，經常這樣做的外掛很多時會變慢。
- 外掛用 `getState()` 讀取箱子、告示牌這類方塊時，CanvasMC 預設直接給世界裡的那一個，Paper 給的是副本。資料夾裡有 `config/canvas-server.yml` 時，LightCone 照它的設定。
- 還在飛的終界珍珠，CanvasMC 另外存成一個檔案。LightCone 會讀進來，之後和原版一樣存在玩家的存檔。CanvasMC 也會讀玩家的存檔，所以換回去也不會掉。
- `paper-global.yml` 的 `threaded-regions.scheduler: AFFINITY` 可以留著。LightCone 沒有這個排程器，會改用自己的，並在主控台說明。玩家的操作與區域的工作照樣在兩個 tick 之間就處理，不必等到下一個 tick（`regions.tasks-between-ticks`）。各區域執行 tick 的時間也會錯開，不會全部擠在一起（`regions.spread-ticks`）。
- 寬鬆的連線確認（`networking.purpur-alternative-keepalive`）、減少速度封包（`networking.filter-velocity-packet`）與傳送時的載入畫面（`display-world-load-screen-for-cross-region-transfers`）照 CanvasMC 的設定。
- 用 CanvasMC 的指令替各個世界設定的視距與模擬距離會照著用。`spigot.yml` 有寫數字的世界照 `spigot.yml`；CanvasMC 不看那個檔案，兩邊不同時會在主控台說明。
- 木桶或終界箱設成超過 3 列時，LightCone 會停止啟動，不會動到任何檔案，因為多出來的物品會消失。請先在 CanvasMC 拿出那些物品、改回 3 列再換。
- 其他沒有對應的選項，改過的會在啟動時逐項列在主控台。

想保留換回去的選擇，要注意 CanvasMC 在每個世界多存了一個欄位，少了它就會重設那個世界的出生點與難度：

- `config/canvas-server.yml` 要留著。LightCone 看到這個檔案，才會替新建的世界補上這個欄位。
- 沒有 `compat.canvas-data` 這個設定的舊版 LightCone 會弄丟這個欄位。用舊版開過的世界，換回去之前要先用新版載入，再正常關閉伺服器一次。

## 從 Folia 換過來

一樣換掉 jar 就能繼續用原本的資料夾，換之前先停止伺服器並備份。

- 第一次啟動時，`paper-global.yml` 裡有 `threaded-regions` 就當作原本使用 Folia，寫入 `events.native-plugins: false`。LightCone 會在設定檔旁邊留下 `.lightcone`，之後刪掉設定檔重新產生時不再判斷，請留著。標示支援區域執行緒的外掛和原本一樣，收不到傳送、換世界、重生這類事件。專門寫給 Folia 的外掛常自己定時檢查玩家換了世界，再收到事件會處理兩次；測試時有一個依世界分開背包的外掛（Worlds Inventories Folia）因此弄丟物品，在 Paper 上也一樣。
- 同時支援 Paper 的外掛收到這些事件時功能比較完整。確認外掛都沒問題之後，可以改成 `true`。
- 全新的伺服器，或從 Paper 換過來的伺服器，預設會送出這些事件。裝了專門寫給 Folia 的外掛時，建議改成 `false`。
- 其他和 Folia 不同的做法照常開啟，要關閉哪一項見[設定說明](configuration.zh-TW.md)。

## 497 個公開外掛的基本動作

逐行比對的動作有登入、下指令、挖掘與放置方塊、使用箱子與漏斗、打鬥、傳送、進入地獄和死亡重生。以下是第 114 版的結果，跑兩輪，至少一輪完全相同就算相同。會自己開連接埠或必須連到外部服務的外掛沒有列入。

| 結果 | 外掛數 |
| --- | ---: |
| 和 Paper 完全相同 | 445 |
| 有差異，但和相容性無關，例如隨機結果、訊息早晚、顯示的時間 | 26 |
| 會踢掉沒有登入或沒有裝模組的假玩家，所以沒有測到 | 4 |
| 在 Paper 上沒有跑完，無法比對 | 1 |
| 測試環境的 Paper 沒有啟用 | 21 |

- 比之前公開的數字（479 個裡 431 個相同）高，一部分是因為測試工具的等待時間修得更準，不全是伺服器的改進。
- 更早的一輪查出 Level = Border 沒辦法讓別的區域的玩家受傷，已經修好。

## 174 個會影響玩法的外掛

自動執行指令、點選單，LightCone 第 114 版與 Paper 各跑兩場。每個外掛有次數上限，所以不是每個指令和選單都測到。

- 168 個有完整結果。
- 整批沒有停機。
- 168 個裡有 125 個和 Paper 完全相同，第 94 版是 120 個。其餘 43 個裡，38 個在第 94 版就有差異，當時逐一看過紀錄：大多是時間點、隨機或先後順序造成的，少數是設計上的差異。另外 5 個的差異來自隨機結果、先後順序，或測試環境連不到外部網站。
- 第 94 版查出 1 個我們的問題，第 95 版已經修好：IridiumSkyblock 在自己的執行緒讀取方塊時被擋下，建立空島時沒辦法設定生態域。
- 更早的一輪查出兩個問題，也都修好了：PvPManager 關閉伺服器時可能沒有存玩家資料，IridiumSkyblock 建立空島比 Paper 慢很多。

設計上的差異例如：`max-tnt-per-tick` 和 Folia 一樣由每個區域各自計算，Paper 則是整個世界共用。WorldEdit、Towny、SellGUI 原本會因為認出這是 Folia 系列的伺服器而有差異，現在[預設排隊](#自動改成排隊的外掛)，已經和 Paper 相同。

## 14 個大型玩法外掛

由四名假玩家分散在四個區域，照實際玩法操作：

| 玩法 | 外掛 |
| --- | --- |
| 圈地與授權 | GriefPrevention、ClaimChunk |
| 拍賣買賣 | auction-house-plugin、AuctionHousePlus |
| 一格空島 | AOneBlock |
| 決鬥 | Duels-Optimised |
| 自訂方塊與物品 | CraftEngine |
| 任務 | Quests |
| 寵物 | SimplePets |
| RPG 與怪物 | EliteMobs、ValhallaMMO、AuraSkills、CustomDrops、StackMob |

和 Paper 的差異只有隨機結果、先後順序，以及決鬥外掛走自己的 Folia 流程時多出的一行訊息。

## 不重開伺服器就載入、卸載外掛

用 PlugManX 3.2.1 測過，`list`、`info`、`lookup`、`usage`、`deps`、`load`、`unload`、`reload`、`enable`、`disable`、`restart`、`dump`、`check`、`reloadconfig` 和 `reloadmode` 的結果都和 Paper 相同。拿來載入與卸載的外掛有 Chunky、EssentialsX、WorldEdit、WorldGuard、VaultUnlocked 和 GSit。伺服器開好之後才放進去的 jar 也能載入。

測試環境沒有網路，所以有兩件事還沒確認：

- `check` 要連到外部網站查新版本，兩邊都回答查不到。
- LuckPerms 啟動時要下載函式庫，兩邊都啟動失敗，還沒測到它正常運作時的重新載入。

## 舊版用戶端

舊版用戶端可以透過 ViaVersion、ViaBackwards 與 ViaRewind 連線。用協定轉換程式模擬 1.8、1.12.2、1.16.5、1.20.1 與 1.21.4 的用戶端，登入、挖掘與放置方塊、使用箱子、打鬥、傳送與死亡重生的結果都和 Paper 相同；還沒有用真正的舊版遊戲測過。

## 自動改成排隊的外掛

有些外掛標示支援區域執行緒，直接執行時卻會少做事或出錯。測出來的 8 個預設改成排隊執行，結果和 Paper 相同：

| 外掛 | 直接執行時 |
| --- | --- |
| ArmorStandEditor | 鎖定的盔甲座不會用發光顏色標示 |
| ClearLag++ | 不能用指令卸載區塊，也不能自動卸載 |
| DeluxeHub | 隱身與隱藏玩家對其他區域的玩家無效 |
| GSit | 好幾個區域的玩家同時換姿勢會出錯，之後不能重新載入或停用 |
| MythicMobs | 對全世界玩家施放的部分技能只對同一個區域的玩家有效 |
| SellGUI | 不能用指令重新載入設定 |
| Towny | 權限選單不能新增玩家 |
| WorldEdit | 修改其他區域的方塊沒有作用，也不能重生地形或移除實體 |

啟動時主控台會說明。`plugins.queue-known` 可以整個關閉，`plugins.native` 可以逐一改回直接執行。從 CanvasMC 換過來時預設關閉。

代價是它們工作時其他區域要等待。WorldEdit 一次修改約 100 萬格時，其他區域停了約 2.6 秒，和 Paper 相近；改回直接執行就不會停，但不能修改其他區域。其他外掛可能還有同樣的情況。

## 已知問題

- **外掛又多又重時仍然會卡。** 48 名假玩家搭配 41 個外掛時是 17.1 TPS，Paper 是 4.5。外掛一次排進太多同步工作時會分批做，只有那個外掛落後。單獨一件做很久的同步工作不能拆開，所有區域都要等它做完。數字見[效能量測](benchmarks.zh-TW.md#外掛又多又重時)。
- 排隊的外掛越忙，其他區域等待的時間越長，多核心的好處就越少，見[設計第 8.6 節](design.zh-TW.md#86-成本)。
- Folia For All 與 UniversalFolia 做的事 LightCone 已經內建，可以拿掉。Folia For All 留著也不會讓伺服器停止。
- 標示支援區域執行緒的外掛第一次建立世界時，如果別人剛好也在建立世界，後到的可能失敗，主控台會寫「現在不能建立世界」。世界沒有建立，再執行一次就可以。專門寫給 Folia 的 MoreFoWorld 遇過。
- 外掛把伺服器的外掛管理員換成別的類別時，JVM 會直接當掉，CanvasMC 也一樣。

外掛開發者要注意的差異，見[設計第 11.2 節](design.zh-TW.md#112-外掛要注意的差異)。

## 相關設定

- 平常什麼都不用設定。沒有標示支援區域執行緒的外掛會自動排隊，有標示支援的照自己的 Folia 做法執行。
- 想要更好的效能時，先用 `/lightcone plugins` 看哪個排隊的外掛讓別人等最久，再把它換成功能相近、支援 Folia 的外掛。支援 Folia 的外掛大多不用排隊，可以在多顆核心上同時執行。
- 標示支援、但在這裡行為不對的外掛，可以把名稱加進 `plugins.queued`，讓它也排隊。
- 關閉 `plugins.allow-unsupported` 後，和 Folia 一樣只載入標示支援的外掛。

完整說明見[設定說明](configuration.zh-TW.md)。外掛 API 的逐項比對見[外掛 API 測試](../compat/plugin-api/README.zh-TW.md)。
