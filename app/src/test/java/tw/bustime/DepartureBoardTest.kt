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
        timetableDataSource = { error("no timetable") },
        clock = { now },
    )

    /** 某條路線的下一班：看板上那條路線的第一列。 */
    private fun DepartureBoard.nextDepartureOf(routeNumber: String): Departure =
        state.value.departures.first { it.routeNumber == routeNumber }

    /** 某條路線的再下一班那一列；沒有時為 null。 */
    private fun DepartureBoard.secondDepartureOf(routeNumber: String): Departure? =
        state.value.departures.filter { it.routeNumber == routeNumber }.also { check(it.size <= 2) }.getOrNull(1)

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
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328", nextStation = NextStation("永寧轉運站")),
            board.nextDepartureOf("713"),
        )
    }

    @Test
    fun `22 點時所有列依發車時間排序：715 即時 5 分、713 即時 9 分、715 推估 29 分、713 班表 22點51 共 51 分、717 班表 23點11 共 71 分、716 末班駛離`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            listOf(
                Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206", nextStation = NextStation("永寧轉運站")),
                Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328", nextStation = NextStation("永寧轉運站")),
                // 八德轉運站往永寧方向的 KKB-2658 即時 5 分 + 行駛 24 分
                Departure(routeNumber = "715", kind = DepartureKind.Estimated, minutes = 29, busPlate = "KKB-2658", nextStation = NextStation("大義里")),
                // 八德轉運站往永寧方向的班表時刻 22:27 + 行駛 24 分
                scheduled("713", minutes = 51, hour = 22, minute = 51),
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
    fun `八德轉運站那台車和下一班同車牌時，再下一班是上游的下一台車`() = runBlocking {
        val board = board(mapOf("715" to withBadeTowardYongningEtas("715", """[{"busId":"KKA-5206","etaTime":3,"isLast":false}]""")))

        board.refresh()

        assertEquals("KKA-5206", board.nextDepartureOf("715").busPlate)
        assertEquals("KKB-2658", board.secondDepartureOf("715")?.busPlate)
    }

    @Test
    fun `八德轉運站往永寧方向那一筆不存在、缺少 etas 或車缺少車牌時，下一班照常、沒有再下一班`() = runBlocking {
        val missingEstimate = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(""""id":60008""", """"id":60009""") }))
        val missingEtas = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(Regex(""","etas":\[.*]"""), "") }))
        val missingBusPlate = board(mapOf("715" to withBadeTowardYongningEstimate("715") { it.replace(""""busId":"KKB-2658",""", "") }))

        for (board in listOf(missingEstimate, missingEtas, missingBusPlate)) {
            board.refresh()

            assertEquals(
                Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206", nextStation = NextStation("永寧轉運站")),
                board.nextDepartureOf("715"),
            )
            assertEquals(null, board.secondDepartureOf("715"))
        }
    }

    @Test
    fun `推估發車時間和即時發車時間分鐘數相同時，即時排在前面`() = runBlocking {
        val route717Realtime29 = withYongningEstimate("717") {
            it.replace(""""etas":[]""", """"etas":[{"busId":"EEE-555","etaTime":29,"isLast":false}]""")
        }
        val board = board(mapOf("717" to route717Realtime29))

        board.refresh()

        assertEquals(
            listOf(
                Triple("715", DepartureKind.Realtime, 5),
                Triple("713", DepartureKind.Realtime, 9),
                Triple("717", DepartureKind.Realtime, 29),
                Triple("715", DepartureKind.Estimated, 29),
                Triple("713", DepartureKind.Scheduled, 51),
                Triple("717", DepartureKind.Scheduled, 79),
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
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328", nextStation = NextStation("永寧轉運站")),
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
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 12, busPlate = "CCC-333", nextStation = NextStation("永寧轉運站")),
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
                "717" to DepartureKind.Scheduled,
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

        assertEquals(listOf("713", "715", "715", "713", "717", "716"), board.state.value.departures.map { it.routeNumber })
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
            Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206", nextStation = NextStation("永寧轉運站")),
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
                Triple("715", DepartureKind.Estimated, 29),
                Triple("713", DepartureKind.Realtime, 30),
                Triple("713", DepartureKind.Scheduled, 51),
                Triple("717", DepartureKind.Scheduled, 71),
                Triple("716", DepartureKind.NoDeparture, null),
            ),
            board.state.value.departures.map { Triple(it.routeNumber, it.kind, it.minutes) },
        )
        assertEquals(
            Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206", nextStation = NextStation("永寧轉運站")),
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

        assertEquals(listOf("715", "713", "715", "713", "717", "716"), board.state.value.departures.map { it.routeNumber })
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
            timetableDataSource = { error("no timetable") },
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
            timetableDataSource = { error("no timetable") },
            clock = { tenPm },
        )
        board.refresh()

        networkDown = false
        board.refresh()

        assertEquals(false, board.state.value.lastRefreshFailed)
        assertEquals(tenPm, board.state.value.dataTime)
        assertEquals(6, board.state.value.departures.size) // 四條路線，713、715 另有再下一班
    }

    @Test
    fun `更新進行中時看板狀態是載入中，完成後不是`() = runBlocking {
        val response = CompletableDeferred<Unit>()
        val board = DepartureBoard(
            routeDataSource = { routeNumber ->
                response.await()
                fixture(routeNumber)
            },
            timetableDataSource = { error("no timetable") },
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
            timetableDataSource = { error("no timetable") },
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
            timetableDataSource = { error("no timetable") },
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
        assertEquals(6, board.state.value.departures.size) // 四條路線，713、715 另有再下一班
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

    /** 2026-12-28 16:54 實際抓到的四條路線與當天班表。 */
    private fun boardAt1654(
        overrides: Map<String, String> = emptyMap(),
        onTimetableFetch: (String) -> Unit = {},
        now: () -> LocalDateTime = { LocalDateTime.of(2026, 12, 28, 16, 54, 32) },
    ): DepartureBoard = DepartureBoard(
        routeDataSource = { overrides[it] ?: fixture("$it-1654") },
        timetableDataSource = { onTimetableFetch(it); javaClass.getResource("/timetable-$it.json")!!.readText() },
        clock = { now() },
    )

    /** 716 的下一班是即時車 KKB-2610；`badeEtas` 是八德轉運站往永寧方向的 etas。 */
    private fun route716WithRealtimeNext(badeEtas: String = "[]"): String {
        val etas = Regex(""""etas": ?\[[^\]]*]""")
        fun String.withEtas(stationId: Int, goBack: Int, value: String): String {
            val estimate = Regex("""\{"id": ?$stationId, ?"goBack": ?$goBack,[^\]]*]""").find(this)!!.value
            return replace(estimate, estimate.replace(etas, """"etas":$value"""))
        }
        return fixture("716-1654")
            .withEtas(9566, 2, """[{"busId":"KKB-2610","etaTime":1,"isLast":false}]""")
            .withEtas(60008, 1, badeEtas)
    }

    private fun scheduled(routeNumber: String, minutes: Int, hour: Int, minute: Int) = Departure(
        routeNumber = routeNumber,
        kind = DepartureKind.Scheduled,
        minutes = minutes,
        busPlate = null,
        scheduledTime = LocalTime.of(hour, minute),
    )

    @Test
    fun `715 尚未發車時，用班表推算出兩班`() = runBlocking {
        val board = boardAt1654()

        board.refresh()

        // 起點 17:15、17:30 發車 + 到八德 33 分 + 到永寧 24 分
        assertEquals(scheduled("715", minutes = 78, hour = 18, minute = 12), board.nextDepartureOf("715"))
        assertEquals(scheduled("715", minutes = 93, hour = 18, minute = 27), board.secondDepartureOf("715"))
    }

    @Test
    fun `716 下一班是即時、後車還沒從八德發車時，再下一班用八德的班表時刻推算`() = runBlocking {
        val board = boardAt1654(mapOf("716" to route716WithRealtimeNext()))

        board.refresh()

        assertEquals("KKB-2610", board.nextDepartureOf("716").busPlate)
        assertEquals(scheduled("716", minutes = 35, hour = 17, minute = 29), board.secondDepartureOf("716"))
    }

    @Test
    fun `下一班還沒過八德轉運站、上游也沒有別的車時，再下一班用班表推算`() = runBlocking {
        val board = boardAt1654(mapOf("716" to route716WithRealtimeNext("""[{"busId":"KKB-2610","etaTime":0,"isLast":false}]""")))

        board.refresh()

        assertEquals(scheduled("716", minutes = 35, hour = 17, minute = 29), board.secondDepartureOf("716"))
    }

    @Test
    fun `下一班還沒過八德轉運站時，再下一班是上游的即時車，不跳去用班表`() = runBlocking {
        val board = boardAt1654()

        board.refresh()

        // KKA-3222 到大義里 31 分，下一班從下一站到八德 5 分，再加到永寧 24 分
        assertEquals(
            Departure(routeNumber = "717", kind = DepartureKind.Estimated, minutes = 60, busPlate = "KKA-3222", nextStation = NextStation("龍文街口")),
            board.secondDepartureOf("717"),
        )
    }

    @Test
    fun `下一班是班表的最後一班時沒有再下一班`() = runBlocking {
        val board = boardAt1654()

        board.refresh()

        assertEquals(scheduled("716", minutes = 28, hour = 17, minute = 22), board.nextDepartureOf("716"))
        assertEquals(null, board.secondDepartureOf("716"))
    }

    @Test
    fun `下一班是班表發車時間時，再下一班是班表上的後一個班次`() = runBlocking {
        // 下一班改成 16:30 從八德發車，後一個班次是 17:05
        val board = boardAt1654(mapOf("716" to fixture("716-1654").replace("17:05", "16:30").replace("17:22", "16:55")))

        board.refresh()

        assertEquals(scheduled("716", minutes = 1, hour = 16, minute = 55), board.nextDepartureOf("716"))
        assertEquals(scheduled("716", minutes = 35, hour = 17, minute = 29), board.secondDepartureOf("716"))
    }

    /** 716 末班 17:05 已從八德開走，上游在永寧仍給表定 17:22，路上沒有即時車（2026-12-28 17:40 的實際情況）。 */
    private fun board716AfterLastRun(hour: Int, minute: Int): DepartureBoard = boardAt1654(
        mapOf("716" to fixture("716-1654").replace(""""comeTime":"17:05","isSuspended":false""", """"comeTime":"","isSuspended":true""")),
        now = { LocalDateTime.of(2026, 12, 28, hour, minute) },
    )

    @Test
    fun `表定已過超過 10 分鐘且末班已從起點開走時是末班駛離，不留在最上面`() = runBlocking {
        val board = board716AfterLastRun(17, 40)

        board.refresh()

        assertEquals(NoDepartureReason.LastBusDeparted, board.nextDepartureOf("716").noDepartureReason)
        assertEquals("716", board.state.value.departures.last().routeNumber)
        assertEquals(null, board.secondDepartureOf("716"))
    }

    @Test
    fun `表定已過 10 分鐘以內仍是班表發車時間`() = runBlocking {
        val board = board716AfterLastRun(17, 32)

        board.refresh()

        assertEquals(DepartureKind.Scheduled, board.nextDepartureOf("716").kind)
        assertEquals(true, board.nextDepartureOf("716").isScheduledTimePassed)
    }

    @Test
    fun `表定已過超過 10 分鐘但今天還有班次時，用當天班表推算兩班`() = runBlocking {
        val board = boardAt1654(
            mapOf("716" to fixture("716-1654").replace("17:22", "13:05").replace("17:05", "13:40")),
            now = { LocalDateTime.of(2026, 12, 28, 13, 20) },
        )

        board.refresh()

        // 八德 13:40、13:50 發車 + 到永寧 24 分
        assertEquals(scheduled("716", minutes = 44, hour = 14, minute = 4), board.nextDepartureOf("716"))
        assertEquals(scheduled("716", minutes = 54, hour = 14, minute = 14), board.secondDepartureOf("716"))
    }

    @Test
    fun `班表同一天只抓一次，隔天重新抓`() = runBlocking {
        var now = LocalDateTime.of(2026, 12, 28, 16, 54)
        val fetched = mutableListOf<String>()
        val board = boardAt1654(onTimetableFetch = { fetched += it }, now = { now })

        board.refresh()
        board.refresh()
        assertEquals(1, fetched.count { it == "715" })

        now = now.plusDays(1)
        board.refresh()
        assertEquals(2, fetched.count { it == "715" })
    }

    @Test
    fun `班表抓取失敗時仍顯示下一班的狀態，不算路線抓取失敗`() = runBlocking {
        val board = boardAt1654(onTimetableFetch = { throw IOException("network down") })

        board.refresh()

        assertEquals(NoDepartureReason.NotYetDeparted, board.nextDepartureOf("715").noDepartureReason)
        assertEquals(null, board.secondDepartureOf("715"))
    }

    @Test
    fun `即時的下一站是永寧轉運站，推估的下一站是後面那台車的下一站`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(NextStation("永寧轉運站"), board.nextDepartureOf("715").nextStation)
        assertEquals(NextStation("大義里"), board.secondDepartureOf("715")?.nextStation)
    }

    @Test
    fun `即時車還沒過八德轉運站時，下一站是它最先到的那一站，進站中時標示進站中`() = runBlocking {
        val board = boardAt1654()

        board.refresh()

        assertEquals(NextStation("大成龍門社區", isArriving = true), board.nextDepartureOf("717").nextStation)
        assertEquals(NextStation("龍文街口"), board.secondDepartureOf("717")?.nextStation)
    }

    @Test
    fun `車在永寧轉運站進站中時，下一站是永寧轉運站並標示進站中`() = runBlocking {
        val board = boardAt1654()

        board.refresh()

        assertEquals(NextStation("永寧轉運站", isArriving = true), board.nextDepartureOf("713").nextStation)
    }

    @Test
    fun `即時車只出現在永寧轉運站往八德方向那一筆時，下一站是永寧轉運站`() = runBlocking {
        val board = board(mapOf("713" to route713WithEtas(towardBade = false, etas = "[]")))

        board.refresh()

        assertEquals(NextStation("永寧轉運站"), board.nextDepartureOf("713").nextStation)
    }

    @Test
    fun `班表發車時間、無發車時間和抓取失敗沒有下一站`() = runBlocking {
        val board = board(failingRoutes = setOf("713"))

        board.refresh()

        assertEquals(
            listOf(DepartureKind.FetchFailed to null, DepartureKind.NoDeparture to null, DepartureKind.Scheduled to null),
            listOf("713", "716", "717").map { board.nextDepartureOf(it) }.map { it.kind to it.nextStation },
        )
    }

    /** 713 的 FAB-328 還有 [etaTime] 分到永寧，GPS 在永寧轉運站南方約 111 公尺、西方約 101 公尺，直線約 150 公尺。 */
    private fun route713WithGps(etaTime: Int, gpsBusPlate: String = "FAB-328"): String =
        withGps("713", busPlate = "FAB-328", etaTime = etaTime, gpsBusPlate = gpsBusPlate, lat = 24.9647346, lon = 121.434141)

    /** 某條路線的下一班是 [busPlate]，還有 [etaTime] 分到永寧；上游只有 [gpsBusPlate] 這台車的 GPS。 */
    private fun withGps(routeNumber: String, busPlate: String, etaTime: Int, gpsBusPlate: String, lat: Double, lon: Double): String =
        withYongningEstimate(routeNumber) {
            it.replace(Regex(""""etas":\[.*]"""), """"etas":[{"busId":"$busPlate","etaTime":$etaTime,"isLast":false}]""")
        }
            .replace(Regex("""("node":\{"id":9566,"name":"[^"]*")\}"""), """$1,"lat":24.9657346,"lon":121.435141}""")
            .replace(""""route":{""", """"route":{"buses":{"edges":[{"node":{"id":"$gpsBusPlate","lat":$lat,"lon":$lon}}]},""")

    @Test
    fun `都是即將發車時依距離由近到遠排序，沒有距離的排在後面，最快一班是最近的那台`() = runBlocking {
        val board = board(
            mapOf(
                "713" to route713WithGps(etaTime = 1),
                "715" to withGps("715", busPlate = "KKA-5206", etaTime = 2, gpsBusPlate = "KKA-5206", lat = 24.9652346, lon = 121.435141),
                "717" to withGps("717", busPlate = "KKA-1251", etaTime = 0, gpsBusPlate = "AAA-111", lat = 24.9657346, lon = 121.435141),
            ),
        )

        board.refresh()

        assertEquals(listOf("715", "713", "717"), board.state.value.departures.take(3).map { it.routeNumber })
        assertEquals("715", board.state.value.fastest?.routeNumber)
    }

    @Test
    fun `即將發車時，下一站附上車輛 GPS 到永寧轉運站的距離，取到 10 公尺`() = runBlocking {
        val board = board(mapOf("713" to route713WithGps(etaTime = 2)))

        board.refresh()

        assertEquals(NextStation("永寧轉運站", distanceToYongningMeters = 150), board.nextDepartureOf("713").nextStation)
    }

    @Test
    fun `還沒到即將發車，但下一站是永寧轉運站時也附上距離`() = runBlocking {
        val board = board(mapOf("713" to route713WithGps(etaTime = 12)))

        board.refresh()

        assertEquals(NextStation("永寧轉運站", distanceToYongningMeters = 150), board.nextDepartureOf("713").nextStation)
    }

    @Test
    fun `還沒到即將發車，下一站也不是永寧轉運站時，有 GPS 也不附距離`() = runBlocking {
        val busPlate = board().also { it.refresh() }.secondDepartureOf("715")!!.busPlate!!
        val json = withGps("715", busPlate = "KKA-5206", etaTime = 4, gpsBusPlate = busPlate, lat = 24.9652346, lon = 121.435141)
        val board = board(mapOf("715" to json))

        board.refresh()

        assertEquals(NextStation("大義里"), board.secondDepartureOf("715")?.nextStation)
    }

    @Test
    fun `即將發車但上游的車輛清單是 null 時，仍顯示下一站但不附距離`() = runBlocking {
        val json = route713WithGps(etaTime = 2).replace(Regex(""""buses":\{"edges":\[.*?]}"""), """"buses":{"edges":null}""")
        val board = board(mapOf("713" to json))

        board.refresh()

        assertEquals(NextStation("永寧轉運站"), board.nextDepartureOf("713").nextStation)
    }

    @Test
    fun `即將發車但上游沒有這台車的 GPS 時，仍顯示下一站但不附距離`() = runBlocking {
        val board = board(mapOf("713" to route713WithGps(etaTime = 2, gpsBusPlate = "AAA-111")))

        board.refresh()

        assertEquals(NextStation("永寧轉運站"), board.nextDepartureOf("713").nextStation)
    }
}
