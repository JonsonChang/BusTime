# 03: 無發車時間的四種原因

**What to build:** 給不出發車時間的關注路線排在清單最後，依路線號碼排序，並顯示原因：今日未營運、末班駛離、改道不停靠或未發車。判定順序和網站前端相同，詳見 `../spec.md` 的「發車時間判定規則」。

**Blocked by:** 02

**Status:** ready-for-agent

- [ ] 判定順序：`isOperationDay == false` → 今日未營運；`isSuspended` → 末班駛離；`isConstruction || isEvent` → 改道不停靠；`etas` 為空且 `comeTime == ""` → 未發車
- [ ] 無發車時間的路線排在所有有發車時間的路線後面，彼此之間依路線號碼排序
- [ ] 測試：`fixtures/route-716.json` 判定為末班駛離，且排在最後
- [ ] 測試：用改寫過的 fixture 或 inline JSON，涵蓋其餘三種原因，以及多個條件同時成立時的優先順序
- [ ] 畫面上，這類路線顯示原因文字，以灰色或低調的樣式呈現
