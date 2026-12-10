# 03: 無發車時間的四種原因

**What to build:** 給不出發車時間的關注路線排在清單最後，依路線號碼排序，並顯示原因：今日未營運、末班駛離、改道不停靠或未發車。判定順序和網站前端相同，詳見 `../spec.md` 的「發車時間判定規則」。

**Blocked by:** 02

**Status:** ready-for-human

- [x] 判定順序：`isOperationDay == false` → 今日未營運；`isSuspended` → 末班駛離；`isConstruction || isEvent` → 改道不停靠；`etas` 為空且 `comeTime == ""` → 未發車
- [x] 無發車時間的路線排在所有有發車時間的路線後面，彼此之間依路線號碼排序
- [x] 測試：`fixtures/route-716.json` 判定為末班駛離，且排在最後
- [x] 測試：用改寫過的 fixture 或 inline JSON，涵蓋其餘三種原因，以及多個條件同時成立時的優先順序
- [x] 畫面上，這類路線顯示原因文字，以灰色或低調的樣式呈現

## Comments

**2026-12-10（實作）**

- `DepartureKind` 新增 `NoDeparture`，新增 `NoDepartureReason`（`NotOperatingToday` 今日未營運、`LastBusDeparted` 末班駛離、`Detoured` 改道不停靠、`NotYetDeparted` 未發車）；`Departure.minutes` 改為可為 null（無發車時間時為 null），新增 `noDepartureReason`。04 的「抓取失敗」可以再加一個 `DepartureKind`，同樣 `minutes = null`，排序會自動放到最後。
- 判定順序照 spec：`isOperationDay == false` → `isSuspended` → `isConstruction || isEvent` → `etas` 不為空時為即時發車時間 → `comeTime` 為 HH:mm 時為班表發車時間 → 其他為未發車。fixture 沒有 `isConstruction`／`isEvent` 欄位，缺欄位視為 false。
- 與 spec 的差異：spec 的規則 4 只寫「`etas` 為空且 `comeTime == ""` → 未發車」，規則 6 假設 `comeTime` 一定是 HH:mm。實作把「`etas` 為空且 `comeTime` 不是 HH:mm」（例如「進站中」）也判定為未發車，依據 user story 14「還沒有任何時間資料的路線顯示未發車」，避免那條路線從清單消失或閃退。
- 排序：有發車時間的列在前（規則同 02），無發車時間的列在後並依路線號碼排序。`DepartureBoardState.fastest` 改為只從有發車時間的列挑選，四條都無發車時間時為 null（02 留下的待辦）。
- 畫面：無發車時間的列顯示「路線號碼　原因」，以灰色半透明呈現。已 build，但沒有在實機上看過樣式。
- 新增 8 個 JVM 單元測試（共 21 個），並更新 02 的兩個整串排序斷言，把 716 放在最後。測試涵蓋：716 fixture 為末班駛離且排在最後；今日未營運；`isConstruction`／`isEvent` 即使有 `etas` 也是改道不停靠；`comeTime` 為空、以及不是 HH:mm 時都是未發車；多條件同時成立時的優先順序；多條無發車時間依路線號碼排序；四條都無發車時間時沒有最快一班。
- 以 mutation 確認測試會抓到這些錯誤：對調「今日未營運／末班駛離」、對調「末班駛離／改道不停靠」、拿掉「無發車時間排最後」。
- `./gradlew :app:testDebugUnitTest` 與 `:app:assembleDebug` 皆通過。`adb devices` 沒有連接任何裝置，實機未驗證，狀態設為 `ready-for-human`。

**2026-12-10（code review，範圍 `502fad7..f11a099`）**

- 已修正：
  - 缺欄位時的預設值。原本 `isOperationDay` 欄位不存在就被當成 false，會誤判為今日未營運；`isConstruction`／`isEvent` 為 JSON `null` 時則會丟例外。先寫兩個失敗測試，再改成：旗標不存在或為 null 時用預設值，`isOperationDay` 預設 true、其餘預設 false。
  - 補上「改道不停靠優先於班表發車時間」的測試。
  - 畫面上清單列合併為同一個 `Text`，無發車時間只用顏色區分，`timeText()` 會回傳原因文字。原本寫了卻執行不到的分支和重複的樣式都已移除，原因為 null 時也不會印出 "null"。
  - 測試 helper `with` 改名為 `withEstimateFlag`，「進站中」改為直接寫中文。
  - 更正本票上方留言的測試數量：新增 8 個，不是 9 個。
  - 修正後共 24 個單元測試，與 `assembleDebug` 皆通過。
- 已知限制：「無發車時間的列彼此依路線號碼排序」的測試和 02 一樣守不住實作。看板本來就依路線號碼順序抓取，排序又是穩定排序，從看板狀態無法區分。
- 判斷後不改：
  - 原因的中文文字放在 UI（`NoDepartureReason.text()`），看板狀態只提供 enum，測試只斷言 enum。
  - `Departure` 用 `kind`／`minutes`／`noDepartureReason` 三個欄位表達同一件事（改成 sealed class 可以消除不合理的組合），看板只會產生合法組合，目前不重構。

**實機驗證（2026-12-10，無線 adb 10.10.1.168:39701）**

- 協調者在實機上確認 716、717 顯示「末班駛離」且為灰色；我用 `c78381c` 冷啟動截圖也看到同樣結果。
