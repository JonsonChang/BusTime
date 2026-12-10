# 01: 骨架打通——在手機上看到 713 的即時發車時間

**What to build:** 建立「永寧發車」Android app，打通整條路：HTTP 路線資料來源 → 發車看板 → ViewModel → 畫面。打開 app 會看到 713 往八德方向在永寧轉運站的即時發車時間，例如「713　9 分　FAB-328　即時」。這一票的發車看板只需要處理即時發車時間（`etas` 不為空的情況）。規格見 `../spec.md`，資料來源見 ADR-0001，用語依 `GLOSSARY.md`。

**Blocked by:** None (can start immediately)

**Status:** ready-for-agent

- [ ] Kotlin + Jetpack Compose 專案建在 repo 根目錄，package 為 `tw.bustime`，app 名稱「永寧發車」，minSdk 26，使用 `D:\src\AndroidSDK`，有 `INTERNET` 權限
- [ ] 發車看板依賴「路線資料來源」和「時鐘」兩個介面，對外提供「更新」動作和一份看板狀態
- [ ] 正式的 HTTP 路線資料來源會對 ebus GraphQL 送出 spec 中的查詢，回傳原始 JSON
- [ ] 發車看板取 station id 9566、`goBack == 2` 的那一筆，即時發車時間取 `etas` 中最小的 `etaTime`，車牌取同一筆的 `busId`
- [ ] 先寫測試（TDD）：用假的路線資料來源回傳 `fixtures/route-713.json`，看板狀態要是「713、即時、9 分、FAB-328」
- [ ] 單元測試通過，build 得出 debug APK，裝到實機上看得到 713 的即時發車時間
