# 直接使用桃園 ebus GraphQL，不使用 TDX

發車時間資料直接取自桃園公車動態網站背後的 GraphQL 端點（`https://ebus.tycg.gov.tw/ebus/graphql`，以 `route(xno)` 查站序與 `estimateTimes`），不使用交通部 TDX 官方 API。這是個人自用的 app，ebus 不用註冊、不用管理 client secret 或 OAuth token，而且回傳的資料和使用者平常看的網頁一致。

## Consequences

這是非公開 API，沒有相容性承諾，網站改版可能導致 app 失效。到時候要重新從網站的 JS bundle 找出查詢語法，或改接 TDX。
