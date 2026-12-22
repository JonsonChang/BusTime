package tw.bustime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.time.LocalDateTime
import java.time.LocalTime

class DepartureBoardTest {

    private val tenPm = LocalDateTime.of(2026, 12, 10, 22, 0)

    private fun fixture(routeNumber: String): String =
        javaClass.getResource("/route-$routeNumber.json")!!.readText()

    /** 用 fixture 當路線資料來源；`overrides` 可替換個別路線的回應，`failingRoutes` 的路線會丟出錯誤。 */
    private fun board(
        overrides: Map<String, String> = emptyMap(),
        failingRoutes: Set<String> = emptySet(),
        now: LocalDateTime = tenPm,
    ): DepartureBoard = DepartureBoard(
        routeDataSource = { routeNumber ->
            if (routeNumber in failingRoutes) throw IOException("network down")
            overrides[routeNumber] ?: fixture(routeNumber)
        },
        clock = { now },
    )

    /** 某條路線的下一班那一列（不是推估列）。 */
    private fun DepartureBoard.nextDepartureOf(routeNumber: String): Departure =
        state.value.departures.single { it.routeNumber == routeNumber && it.kind != DepartureKind.Estimated }

    /** 某條路線的再下一班那一列；沒有時為 null。 */
    private fun DepartureBoard.secondDepartureOf(routeNumber: String): Departure? =
        state.value.departures.singleOrNull { it.routeNumber == routeNumber && it.kind == DepartureKind.Estimated }

    /** 改寫 fixture 中某站某方向那一筆 estimate 的 JSON。 */
    private fun withEstimate(routeNumber: String, stationId: Int, goBack: Int, rewrite: (String) -> String): String {
        val json = fixture(routeNumber)
        val estimate = Regex("""\{"id":$stationId,"goBack":$goBack,[^\]]*]""").find(json)!!.value
        val rewritten = rewrite(estimate)
        check(rewritten != estimate) { "rewrite did not change the estimate" }
        return json.replace(estimate, rewritten)
    }

    /** 改寫 fixture 中永寧轉運站往八德方向（或另一方向）那一筆 estimate 的 JSON。 */
    private fun withYongningEstimate(routeNumber: String, towardBade: Boolean = true, rewrite: (String) -> String): String =
        withEstimate(routeNumber, stationId = 9566, goBack = if (towardBade) 2 else 1, rewrite)

    /** 改寫 fixture 中八德轉運站往永寧方向那一筆 estimate 的 JSON。 */
    private fun withBadeTowardYongningEstimate(routeNumber: String, rewrite: (String) -> String): String =
        withEstimate(routeNumber, stationId = 60008, goBack = 1, rewrite)

    /** 改寫 fixture 中八德轉運站往永寧方向那一筆 estimate 的 etas。 */
    private fun withBadeTowardYongningEtas(routeNumber: String, etas: String): String =
        withBadeTowardYongningEstimate(routeNumber) { it.replace(Regex(""""etas":\[.*]"""), """"etas":$etas""") }

    private fun String.notOperatingToday() = replace(""""isOperationDay":true""", """"isOperationDay":false""")

    /** 在 estimate 加上 fixture 裡沒有的欄位（例如 isConstruction、isEvent），值為 JSON 字面值。 */
    private fun String.withEstimateFlag(field: String, jsonValue: Any) =
        replace(""""isSuspended":""", """"$field":$jsonValue,"isSuspended":""")

    private fun route713WithEtas(towardBade: Boolean, etas: String): String =
        withYongningEstimate("713", towardBade) { it.replace(Regex(""""etas":\[.*]"""), """"etas":$etas""") }

    private fun route717ScheduledAt(comeTime: String): String =
        withYongningEstimate("717") { it.replace(""""comeTime":"23:11"""", """"comeTime":"$comeTime"""") }

    @Test
    fun `713 往八德方向在永寧轉運站的即時發車時間是 9 分、車牌 FAB-328`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328"),
            board.nextDepartureOf("713"),
        )
    }

    @Test
    fun `22 點時所有列依發車時間排序：715 即時 5 分、713 即時 9 分、715 推估 24 分、717 班表 23點11 共 71 分、716 末班駛離`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            listOf(
                Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206"),
                Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328"),
                // 八德轉運站往永寧方向的 KKB-2658 即時 5 分 + 行駛 19 分
                Departure(routeNumber = "715", kind = DepartureKind.Estimated, minutes = 24, busPlate = "KKB-2658"),
                Departure(
                    routeNumber = "717",
                    kind = DepartureKind.Scheduled,
                    minutes = 71,
                    busPlate = null,
                    scheduledTime = LocalTime.of(23, 11),
                ),
                Departure(
                    routeNumber = "716",
                    kind = DepartureKind.NoDeparture,
                    minutes = null,
                    busPlate = null,
                    noDepartureReason = NoDepartureReason.LastBusDeparted,
                ),
            ),
            board.state.value.departures,
        )
    }

    @Test
    fun `下一班是班表發車時間時，即使八德轉運站有即時車也沒有再下一班`() = runBlocking {
        val board = board(mapOf("717" to withBadeTowardYongningEtas("717", """[{"busId":"KKA-9999","etaTime":10,"isLast":false}]""")))

        board.refresh()

        assertEquals(DepartureKind.Scheduled, board.nextDepartureOf("717").kind)
        assertEquals(null, board.secondDepartureOf("717"))
    }

    @Test
    fun `推估發車時間不早於下一班時，改成下一班加 1 分`() = runBlocking {
        val board = board(mapOf("715" to withYongningEstimate("715") { it.replace(""""etaTime":5""", """"etaTime":30""") }))

        board.refresh()

        assertEquals(30, board.nextDepartureOf("715").minutes)
        assertEquals(31, board.secondDepartureOf("715")?.minutes)
    }

    @Test
    fun `八德轉運站那台車和下一班同車牌時沒有再下一班`() = runBlocking {
        val board = board(mapOf("715" to withBadeTowardYongningEtas("715", """[{"busId":"KKA-5206","etaTime":3,"isLast":false}]""")))

        board.refresh()

        assertEquals("KKA-5206", board.nextDepartureOf("715").busPlate)
        assertEquals(null, board.secondDepartureOf("715"))
    }

    @Test
    fun `八德轉運站往永寧方向那一筆不存在、缺少 etas 或車缺少車牌時，下一班照常、沒有再下一班`() = runBlocking {
        val missingEstimate = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(""""id":60008""", """"id":60009""") }))
        val missingEtas = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(Regex(""","etas":\[.*]"""), "") }))
        val missingBusPlate = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(""""busId":"KKB-2658",""", "") }))

        for (board in listOf(missingEstimate, missingEtas, missingBusPlate)) {
            board.refresh()

            assertEquals(
                Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206"),
                board.nextDepartureOf("715"),
            )
            assertEquals(null, board.secondDepartureOf("715"))
        }
    }

    @Test
    fun `推估發車時間和即時發車時間分鐘數相同時，即時排在前面`() = runBlocking {
        val route717Realtime24 = withYongningEstimate("717") {
            it.replace(""""etas":[]""", """"etas":[{"busId":"EEE-555","etaTime":24,"isLast":false}]""")
        }
        val board = board(mapOf("717" to route717Realtime24))

        board.refresh()

        assertEquals(
            listOf(
                Triple("715", DepartureKind.Realtime, 5),
                Triple("713", DepartureKind.Realtime, 9),
                Triple("717", DepartureKind.Realtime, 24),
                Triple("715", DepartureKind.Estimated, 24),
                Triple("716", DepartureKind.NoDeparture, null),
            ),
            board.state.value.departures.map { Triple(it.routeNumber, it.kind, it.minutes) },
        )
    }

    @Test
    fun `只取往八德方向那一筆，不取另一方向`() = runBlocking {
        val board = board(mapOf("713" to route713WithEtas(towardBade = false, etas = """[{"busId":"AAA-111","etaTime":2,"isLast":false}]""")))

        board.refresh()

        assertEquals(
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328"),
            board.nextDepartureOf("713"),
        )
    }

    @Test
    fun `有多筆 etas 時即時發車時間取最小的 etaTime，車牌取同一筆`() = runBlocking {
        val board = board(
            mapOf(
                "713" to route713WithEtas(
                    towardBade = true,
                    etas = """[{"busId":"BBB-222","etaTime":25,"isLast":false},{"busId":"CCC-333","etaTime":12,"isLast":false},{"busId":"DDD-444","etaTime":40,"isLast":true}]""",
                ),
            ),
        )

        board.refresh()

        assertEquals(
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 12, busPlate = "CCC-333"),
            board.nextDepartureOf("713"),
        )
    }

    @Test
    fun `更新成功後資料時間是時鐘的現在時刻`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(tenPm, board.state.value.dataTime)
    }

    @Test
    fun `班表發車時間跨午夜：現在 23點50、表定 00點10 是 20 分`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("00:10")), now = LocalDateTime.of(2026, 12, 10, 23, 50))

        board.refresh()

        assertEquals(20, board.nextDepartureOf("717").minutes)
    }

    @Test
    fun `班表發車時間表定已過但還沒發車時是 0 分`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("21:58")))

        board.refresh()

        assertEquals(0, board.nextDepartureOf("717").minutes)
    }

    @Test
    fun `分鐘數相同時即時發車時間排在班表發車時間前面`() = runBlocking {
        val route713Scheduled = withYongningEstimate("713") {
            it.replace(""""comeTime":"9\u5206"""", """"comeTime":"23:11"""")
                .replace(Regex(""""etas":\[.*]"""), """"etas":[]""")
        }
        val route717Realtime = withYongningEstimate("717") {
            it.replace(""""etas":[]""", """"etas":[{"busId":"EEE-555","etaTime":71,"isLast":false}]""")
        }
        val board = board(mapOf("713" to route713Scheduled, "717" to route717Realtime))

        board.refresh()

        assertEquals(
            listOf(
                "715" to DepartureKind.Realtime,
                "715" to DepartureKind.Estimated,
                "717" to DepartureKind.Realtime,
                "713" to DepartureKind.Scheduled,
                "716" to DepartureKind.NoDeparture,
            ),
            board.state.value.departures.map { it.routeNumber to it.kind },
        )
    }

    @Test
    fun `分鐘數和類型都相同時依路線號碼排序`() = runBlocking {
        val route715SameAs713 = withYongningEstimate("715") {
            it.replace(""""etaTime":5""", """"etaTime":9""")
        }
        val board = board(mapOf("715" to route715SameAs713))

        board.refresh()

        assertEquals(listOf("713", "715", "715", "717", "716"), board.state.value.departures.map { it.routeNumber })
    }

    @Test
    fun `即時發車時間少於 3 分鐘時標示即將發車`() = runBlocking {
        val board = board(
            mapOf(
                "713" to route713WithEtas(towardBade = true, etas = """[{"busId":"FAB-328","etaTime":2,"isLast":false}]"""),
                "715" to withYongningEstimate("715") { it.replace(""""etaTime":5""", """"etaTime":3""") },
            ),
        )

        board.refresh()

        assertEquals(true, board.nextDepartureOf("713").isDepartingSoon)
        assertEquals(false, board.nextDepartureOf("715").isDepartingSoon)
    }

    @Test
    fun `班表發車時間即使是 0 分也不標示即將發車`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("21:58")))

        board.refresh()

        assertEquals(false, board.nextDepartureOf("717").isDepartingSoon)
    }

    @Test
    fun `看板狀態指出最快一班是 715、車牌 KKA-5206`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206"),
            board.state.value.fastest,
        )
    }

    @Test
    fun `推估列比其他路線的列都早時，最快一班仍是第一個有分鐘數的列，也就是同路線的下一班`() = runBlocking {
        val board = board(mapOf("713" to route713WithEtas(towardBade = true, etas = """[{"busId":"FAB-328","etaTime":30,"isLast":false}]""")))

        board.refresh()

        assertEquals(
            listOf(
                Triple("715", DepartureKind.Realtime, 5),
                Triple("715", DepartureKind.Estimated, 24),
                Triple("713", DepartureKind.Realtime, 30),
                Triple("717", DepartureKind.Scheduled, 71),
                Triple("716", DepartureKind.NoDeparture, null),
            ),
            board.state.value.departures.map { Triple(it.routeNumber, it.kind, it.minutes) },
        )
        assertEquals(
            Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206"),
            board.state.value.fastest,
        )
    }

    @Test
    fun `班表發車時間以分鐘為單位換算，不受現在時刻的秒數影響`() = runBlocking {
        val board = board(now = LocalDateTime.of(2026, 12, 10, 22, 0, 30))

        board.refresh()

        assertEquals(71, board.nextDepartureOf("717").minutes)
    }

    @Test
    fun `716 末班駛離是無發車時間，排在所有有發車時間的路線之後`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(listOf("715", "713", "715", "717", "716"), board.state.value.departures.map { it.routeNumber })
        assertEquals(
            Departure(
                routeNumber = "716",
                kind = DepartureKind.NoDeparture,
                minutes = null,
                busPlate = null,
                noDepartureReason = NoDepartureReason.LastBusDeparted,
            ),
            board.nextDepartureOf("716"),
        )
    }

    @Test
    fun `isOperationDay 為 false 時是今日未營運`() = runBlocking {
        val board = board(mapOf("713" to withYongningEstimate("713") { it.notOperatingToday() }))

        board.refresh()

        assertEquals(NoDepartureReason.NotOperatingToday, board.nextDepartureOf("713").noDepartureReason)
    }

    @Test
    fun `isConstruction 或 isEvent 為 true 時是改道不停靠，即使有 etas`() = runBlocking {
        val board = board(
            mapOf(
                "713" to withYongningEstimate("713") { it.withEstimateFlag("isConstruction", true) },
                "715" to withYongningEstimate("715") { it.withEstimateFlag("isEvent", true) },
            ),
        )

        board.refresh()

        assertEquals(NoDepartureReason.Detoured, board.nextDepartureOf("713").noDepartureReason)
        assertEquals(NoDepartureReason.Detoured, board.nextDepartureOf("715").noDepartureReason)
    }

    @Test
    fun `etas 為空且 comeTime 為空字串時是未發車`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("")))

        board.refresh()

        assertEquals(NoDepartureReason.NotYetDeparted, board.nextDepartureOf("717").noDepartureReason)
    }

    @Test
    fun `etas 為空且 comeTime 不是 HH點mm 時也是未發車，不會從清單消失`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("進站中")))

        board.refresh()

        assertEquals(NoDepartureReason.NotYetDeparted, board.nextDepartureOf("717").noDepartureReason)
    }

    @Test
    fun `多個條件同時成立時依判定順序：今日未營運優先於末班駛離，末班駛離優先於改道不停靠`() = runBlocking {
        val board = board(
            mapOf(
                // 716 本身 isSuspended
                "716" to withYongningEstimate("716") { it.notOperatingToday().withEstimateFlag("isConstruction", true) },
                "717" to withYongningEstimate("717") {
                    it.replace(""""isSuspended":false""", """"isSuspended":true""").withEstimateFlag("isEvent", true)
                },
            ),
        )

        board.refresh()

        assertEquals(NoDepartureReason.NotOperatingToday, board.nextDepartureOf("716").noDepartureReason)
        assertEquals(NoDepartureReason.LastBusDeparted, board.nextDepartureOf("717").noDepartureReason)
    }

    @Test
    fun `多條無發車時間的路線排在有發車時間的路線之後，彼此依路線號碼排序`() = runBlocking {
        val board = board(
            mapOf(
                "713" to withYongningEstimate("713") { it.notOperatingToday() },
                "715" to withYongningEstimate("715") { it.withEstimateFlag("isEvent", true) },
            ),
        )

        board.refresh()

        assertEquals(listOf("717", "713", "715", "716"), board.state.value.departures.map { it.routeNumber })
    }

    @Test
    fun `四條路線都無發車時間時沒有最快一班`() = runBlocking {
        val board = board(
            mapOf(
                "713" to withYongningEstimate("713") { it.notOperatingToday() },
                "715" to withYongningEstimate("715") { it.notOperatingToday() },
                "717" to withYongningEstimate("717") { it.notOperatingToday() },
            ),
        )

        board.refresh()

        assertEquals(4, board.state.value.departures.size)
        assertEquals(null, board.state.value.fastest)
    }

    @Test
    fun `改道不停靠優先於班表發車時間`() = runBlocking {
        val board = board(mapOf("717" to withYongningEstimate("717") { it.withEstimateFlag("isEvent", true) }))

        board.refresh()

        assertEquals(NoDepartureReason.Detoured, board.nextDepartureOf("717").noDepartureReason)
    }

    @Test
    fun `回應缺少 isOperationDay 欄位時不判定為今日未營運`() = runBlocking {
        val board = board(mapOf("713" to withYongningEstimate("713") { it.replace(""","isOperationDay":true""", "") }))

        board.refresh()

        assertEquals(DepartureKind.Realtime, board.nextDepartureOf("713").kind)
    }

    @Test
    fun `isConstruction 或 isEvent 為 JSON null 時視為 false`() = runBlocking {
        val board = board(
            mapOf(
                "713" to withYongningEstimate("713") {
                    it.withEstimateFlag("isConstruction", "null").withEstimateFlag("isEvent", "null")
                },
            ),
        )

        board.refresh()

        assertEquals(DepartureKind.Realtime, board.nextDepartureOf("713").kind)
    }

    @Test
    fun `單一路線抓取失敗時那一列標示抓取失敗並排在最後，其他列照常顯示`() = runBlocking {
        val board = board(failingRoutes = setOf("713"))

        board.refresh()

        assertEquals(
            listOf(
                "715" to DepartureKind.Realtime,
                "715" to DepartureKind.Estimated,
                "717" to DepartureKind.Scheduled,
                "713" to DepartureKind.FetchFailed,
                "716" to DepartureKind.NoDeparture,
            ),
            board.state.value.departures.map { it.routeNumber to it.kind },
        )
        assertEquals(null, board.nextDepartureOf("713").minutes)
        assertEquals(false, board.state.value.lastRefreshFailed)
        assertEquals(tenPm, board.state.value.dataTime)
    }

    @Test
    fun `單一路線回應無法解析時也標示抓取失敗`() = runBlocking {
        val board = board(overrides = mapOf("715" to "<html>502 Bad Gateway</html>"))

        board.refresh()

        assertEquals(DepartureKind.FetchFailed, board.nextDepartureOf("715").kind)
        assertEquals(DepartureKind.Realtime, board.nextDepartureOf("713").kind)
    }

    @Test
    fun `全部路線都抓取失敗時保留上一次的看板，標示更新失敗，資料時間不變`() = runBlocking {
        var networkDown = false
        var now = tenPm
        val board = DepartureBoard(
            routeDataSource = { routeNumber ->
                if (networkDown) throw IOException("airplane mode")
                fixture(routeNumber)
            },
            clock = { now },
        )
        board.refresh()
        val lastGoodDepartures = board.state.value.departures

        networkDown = true
        now = tenPm.plusSeconds(30)
        board.refresh()

        assertEquals(lastGoodDepartures, board.state.value.departures)
        assertEquals(tenPm, board.state.value.dataTime)
        assertEquals(true, board.state.value.lastRefreshFailed)
    }

    @Test
    fun `第一次載入就全部失敗時看板狀態是失敗且沒有任何列`() = runBlocking {
        val board = board(failingRoutes = setOf("713", "715", "716", "717"))

        board.refresh()

        assertEquals(emptyList<Departure>(), board.state.value.departures)
        assertEquals(true, board.state.value.lastRefreshFailed)
        assertEquals(null, board.state.value.dataTime)
    }

    @Test
    fun `更新失敗後再次更新成功時清除更新失敗並更新資料時間`() = runBlocking {
        var networkDown = true
        val board = DepartureBoard(
            routeDataSource = { routeNumber ->
                if (networkDown) throw IOException("airplane mode")
                fixture(routeNumber)
            },
            clock = { tenPm },
        )
        board.refresh()

        networkDown = false
        board.refresh()

        assertEquals(false, board.state.value.lastRefreshFailed)
        assertEquals(tenPm, board.state.value.dataTime)
        assertEquals(5, board.state.value.departures.size) // 四條路線，715 另有再下一班
    }

    @Test
    fun `更新進行中時看板狀態是載入中，完成後不是`() = runBlocking {
        val response = CompletableDeferred<Unit>()
        val board = DepartureBoard(
            routeDataSource = { routeNumber ->
                response.await()
                fixture(routeNumber)
            },
            clock = { tenPm },
        )

        val refreshing = launch { board.refresh() }
        yield()
        val whileRefreshing = board.state.value.isLoading
        response.complete(Unit)
        refreshing.join()

        assertEquals(true, whileRefreshing)
        assertEquals(false, board.state.value.isLoading)
    }

    @Test
    fun `更新途中被取消時不會卡在載入中`() = runBlocking {
        val board = DepartureBoard(
            routeDataSource = { awaitCancellation() },
            clock = { tenPm },
        )

        val refreshing = launch { board.refresh() }
        yield()
        refreshing.cancelAndJoin()

        assertEquals(false, board.state.value.isLoading)
    }

    @Test
    fun `已有更新進行中時，再次更新不會重複抓取`() = runBlocking {
        val response = CompletableDeferred<Unit>()
        var fetchCount = 0
        val board = DepartureBoard(
            routeDataSource = { routeNumber ->
                if (routeNumber == "713") fetchCount++
                response.await()
                fixture(routeNumber)
            },
            clock = { tenPm },
        )

        val first = launch { board.refresh() }
        yield()
        val second = launch { board.refresh() } // 例如自動更新途中使用者下拉
        yield()
        val fetchCountWhileFirstRunning = fetchCount
        val stillLoading = board.state.value.isLoading
        response.complete(Unit)
        joinAll(first, second)

        assertEquals(1, fetchCountWhileFirstRunning)
        assertEquals(true, stillLoading)
        assertEquals(5, board.state.value.departures.size) // 四條路線，715 另有再下一班
    }

    @Test
    fun `有 etas 時即使缺少 comeTime 欄位仍是即時發車時間`() = runBlocking {
        val board = board(mapOf("713" to withYongningEstimate("713") { it.replace(""""comeTime":"9\u5206",""", "") }))

        board.refresh()

        assertEquals(DepartureKind.Realtime, board.nextDepartureOf("713").kind)
    }

    @Test
    fun `表定時刻已過的班表發車時間標示表定已過，剛好是現在或之後的不標示`() = runBlocking {
        val passed = board(mapOf("717" to route717ScheduledAt("21:58")))
        val rightNow = board(mapOf("717" to route717ScheduledAt("22:00")))
        val later = board()

        passed.refresh()
        rightNow.refresh()
        later.refresh()

        assertEquals(true, passed.nextDepartureOf("717").isScheduledTimePassed)
        assertEquals(false, rightNow.nextDepartureOf("717").isScheduledTimePassed)
        assertEquals(false, later.nextDepartureOf("717").isScheduledTimePassed)
    }

    @Test
    fun `第一次更新之前看板狀態就是載入中`() {
        assertEquals(true, board().state.value.isLoading)
    }
}
