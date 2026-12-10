# 01: 骨架打通——在手機上看到 713 的即時發車時間

**What to build:** 建立「永寧發車」Android app，打通整條路：HTTP 路線資料來源 → 發車看板 → ViewModel → 畫面。打開 app 會看到 713 往八德方向在永寧轉運站的即時發車時間，例如「713　9 分　FAB-328　即時」。這一票的發車看板只需要處理即時發車時間（`etas` 不為空的情況）。規格見 `../spec.md`，資料來源見 ADR-0001，用語依 `GLOSSARY.md`。

**Blocked by:** None (can start immediately)

**Status:** ready-for-human

- [x] Kotlin + Jetpack Compose 專案建在 repo 根目錄，package 為 `tw.bustime`，app 名稱「永寧發車」，minSdk 26，使用 `D:\src\AndroidSDK`，有 `INTERNET` 權限
- [x] 發車看板依賴「路線資料來源」和「時鐘」兩個介面，對外提供「更新」動作和一份看板狀態
- [x] 正式的 HTTP 路線資料來源會對 ebus GraphQL 送出 spec 中的查詢，回傳原始 JSON
- [x] 發車看板取 station id 9566、`goBack == 2` 的那一筆，即時發車時間取 `etas` 中最小的 `etaTime`，車牌取同一筆的 `busId`
- [x] 先寫測試（TDD）：用假的路線資料來源回傳 `fixtures/route-713.json`，看板狀態要是「713、即時、9 分、FAB-328」
- [x] 單元測試通過，build 得出 debug APK，裝到實機上看得到 713 的即時發車時間

## Comments

**2026-12-10（實作）**

- 專案建在 repo 根目錄：AGP 9.3.1、Kotlin 2.3.10、Gradle 9.6.1 wrapper、Compose BOM 2026.06.01，compileSdk 37／targetSdk 36／minSdk 26，package `tw.bustime`，app 名稱「永寧發車」，有 `INTERNET` 權限。JSON 解析用 kotlinx-serialization-json 的 `JsonElement`（不需編譯器外掛），HTTP 用 `HttpURLConnection`（不加額外函式庫）。
- `DepartureBoard` 依賴 `RouteDataSource` 和 `Clock` 兩個介面，對外提供 `refresh()` 與 `state: StateFlow<DepartureBoardState>`；看板狀態目前只有 `departures`（路線號碼、類型、分鐘數、車牌）和 `dataTime`。這一票只看 713、只處理即時發車時間。
- `HttpRouteDataSource` 送出 spec 中的 GraphQL 查詢；同樣的查詢已用腳本實際打過 ebus，有回傳 9566／`goBack == 2` 的資料。
- JVM 單元測試（`DepartureBoardTest`）先寫後實作：fixture 713 → 713、即時、9 分、FAB-328；只取往八德方向；多筆 `etas` 取最小 `etaTime` 與同一筆車牌；資料時間取自時鐘。
- `./gradlew :app:testDebugUnitTest` 與 `:app:assembleDebug` 皆通過，APK 在 `app/build/outputs/apk/debug/app-debug.apk`。
- 實機驗證未完成：`adb devices` 沒有連接任何裝置，最後一項保持未勾選，狀態改為 `ready-for-human`，需要人工安裝到手機確認。
- 已知未處理（留給後續票）：更新失敗時 `refresh()` 會丟出例外，目前 ViewModel 沒有攔截，網路失敗會讓 app 閃退（04 處理）；只在開啟時更新一次，沒有 30 秒自動更新與下拉更新（04）；`etas` 為空等其他判定分支未處理（02、03）。

**2026-12-10（code review，範圍 `f68b345..4520501`）**

- 已修正：變數 `nextEta` 改名為 `nextDeparture`、測試 helper 參數 `goBack` 改為 `towardBade`，依 `GLOSSARY.md` 避免使用 ETA／goBack；`Departure.busPlate` 改為非 null，移除多餘的 `listOfNotNull`（即時發車時間一定有車牌，班表的情況留給 02 再決定）。修正後 4 個單元測試與 `assembleDebug` 皆通過。
- 不修正，留給後續票：fetch 失敗或找不到站點、`etas` 為空時 `refresh()` 會丟例外，ViewModel 未攔截會閃退（03、04）；更新由 ViewModel `init` 觸發，尚未依 lifecycle STARTED 每 30 秒更新（04）；「N 分」格式化在 UI，02 加入「即將發車」時應由看板狀態提供判定，不要放在 UI。
- 判定非問題：畫面文字順序「713　9 分　FAB-328　即時」與本票範例一致。

**實機驗證（2026-12-10，無線 adb 10.10.1.168:39701）**

- 協調者在實機上確認看得到 713 的即時發車時間，最後一項已勾選。
- 我用 `c78381c` 在同一支手機冷啟動截圖，畫面顯示「713　4 分　KKC-1209　即時」。
