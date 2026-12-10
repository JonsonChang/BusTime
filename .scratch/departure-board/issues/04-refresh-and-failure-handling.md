# 04: 自動更新、下拉更新與失敗處理

**What to build:** 畫面在前景時每 30 秒自動更新，切到背景就停；下拉可以立刻更新。畫面顯示資料時間，第一次載入時有載入中提示。網路出問題時看板仍然可用：單一路線失敗時只標記那一列；全部失敗時保留上一次的看板；第一次載入就失敗時顯示明確的錯誤訊息。詳見 `../spec.md` 的「失敗處理」。

**Blocked by:** 02

**Status:** ready-for-human

- [x] ViewModel 在 lifecycle STARTED 時每 30 秒呼叫一次更新，切到背景（STOPPED）就停止
- [x] 下拉就立刻更新
- [x] 看板狀態包含資料時間（最後一次成功更新的時刻）和是否載入中，畫面上顯示出來
- [x] 測試：單一路線的資料來源丟出錯誤時，那一列標示為抓取失敗並排在最後，其他列照常顯示
- [x] 測試：全部路線都失敗時，保留上一次成功的看板，標示「更新失敗」，資料時間不變
- [x] 測試：第一次載入就失敗時，看板狀態是失敗且沒有任何列
- [ ] 實機驗證：開飛航模式後下拉，舊資料仍在並顯示「更新失敗」

## Comments

**2026-12-10（實作）**

- 失敗處理（`DepartureBoard`）：
  - 每條路線各自 try/catch。資料來源丟出錯誤、或回應無法解析（JSON 錯誤、找不到 9566）時，那一列為 `DepartureKind.FetchFailed`（抓取失敗，`minutes = null`），和無發車時間一起排在最後、依路線號碼排序，其他列照常更新。`CancellationException` 照樣往外丟。
  - 四條全部抓取失敗時，保留上一次的看板和資料時間，只把 `lastRefreshFailed` 設為 true；第一次載入就全部失敗時，看板沒有任何列、`lastRefreshFailed` 為 true、`dataTime` 為 null。之後只要有一條成功，就換成新看板並清除失敗旗標。
  - `refresh()` 不再因為抓取失敗而丟出例外，01 留下的閃退路徑已經消除。
  - 單一路線失敗時，`lastRefreshFailed` 維持 false，資料時間照常更新（spec：「單一路線失敗時，只有那一列標示抓取失敗」）。
- 看板狀態新增 `isLoading`（更新進行中為 true）和 `lastRefreshFailed`；`dataTime` 原本就有。
- ViewModel：
  - `refreshEvery30SecondsWhileStarted(lifecycle)` 用 `repeatOnLifecycle(STARTED)`：進入前景時立刻更新一次，之後每 30 秒一次，STOPPED 時取消，回到前景再立刻更新。畫面用 `LaunchedEffect` 呼叫它。
  - `refresh()` 是下拉更新。
  - 原本在 `init` 呼叫的更新已移除，改由前景迴圈負責第一次載入。
- 畫面：
  - 用 `PullToRefreshBox` 下拉更新，`isRefreshing` 對應 `isLoading`。
  - 上方顯示「資料時間 HH:mm:ss」，失敗時加上紅色「更新失敗」。
  - 還沒有任何列時：載入中顯示「載入中…」；第一次就失敗時顯示「無法取得發車時間，請下拉重試」。
  - 抓取失敗的列以灰色顯示「更新失敗」。
- 測試：
  - 新增 9 個測試，共 33 個。
  - `DepartureBoardTest` 新增 6 個：單一路線抓取失敗、單一路線回應無法解析、全部失敗時保留上一次的看板、第一次載入就失敗、失敗後恢復、載入中。
  - 新增 `DepartureBoardViewModelTest` 3 個：用 `kotlinx-coroutines-test` 的虛擬時間和 `LifecycleRegistry.createUnsafe`，驗證前景時立刻更新並每 30 秒更新、背景時停止且回前景立刻更新、下拉立刻更新。
  - 以 mutation（拿掉 `repeatOnLifecycle`）確認背景停止的測試會抓到。
- 與 spec 的差異：spec 的 Testing Decisions 寫「不測：30 秒排程」，這裡依協調者要求，額外加了 ViewModel 這個測試切面來測更新迴圈。
- `./gradlew :app:testDebugUnitTest` 與 `:app:assembleDebug` 皆通過。`adb devices` 沒有連接任何裝置，飛航模式的實機驗證未做、保持未勾選，下拉更新和畫面上的提示也還沒在實機上看過，狀態設為 `ready-for-human`。

**2026-12-10（code review，範圍 `4354043..2d2015c`）**

- 已修正：
  - 更新途中被取消（例如切到背景）時，`isLoading` 會卡在 true。先寫失敗測試，再改用 `try/finally` 收尾。
  - 下拉和自動更新可能同時執行：先完成的那次會提早把載入中清掉，較舊的結果也可能蓋掉較新的結果。先寫失敗測試，再改成「已有更新進行中時，新的 `refresh()` 直接略過」（`Mutex.tryLock`）；正在進行的那次更新完成後，畫面一樣會拿到最新資料。
  - 下拉的轉圈原本每 30 秒自動更新時都會出現，改成只有使用者下拉時才顯示。第一次載入仍顯示「載入中…」。
  - `refreshEvery30SecondsWhileStarted` 改名為 `autoRefreshWhileStarted`，避免名稱和間隔常數重複。
  - `MainActivity.kt` 的 import 恢復字母排序。
  - 修正後共 35 個單元測試，與 `assembleDebug` 皆通過。
- 需要使用者決定：spec 只寫了「單一路線失敗」和「四條全部失敗」兩種情況。目前只要有一條成功，就算整體更新成功：資料時間照常更新、不顯示看板層級的「更新失敗」，失敗的列各自顯示「更新失敗」、不保留上一次的資料。
- 判斷後不改：
  - 資料時間記的是這次更新開始的時刻，和分鐘數換算用的是同一個「現在」，差距只有一次抓取的時間。
  - 單列失敗的文字照 user story 22 使用「更新失敗」，和看板層級的「更新失敗」同字。
  - 「抓取失敗」「資料時間」「更新失敗」尚未收進 `GLOSSARY.md`，留給 `/domain-modeling`。
  - 兩個切換網路狀態的測試各自建立看板，沒有抽成共用的 helper。
