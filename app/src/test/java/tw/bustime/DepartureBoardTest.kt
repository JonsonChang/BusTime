package tw.bustime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.LocalTime

class DepartureBoardTest {

    private val tenPm = LocalDateTime.of(2026, 12, 10, 22, 0)

    private fun fixture(routeNumber: String): String =
        javaClass.getResource("/route-$routeNumber.json")!!.readText()

    /** 用 fixture 當路線資料來源；`overrides` 可替換個別路線的回應。 */
    private fun board(
        overrides: Map<String, String> = emptyMap(),
        now: LocalDateTime = tenPm,
    ): DepartureBoard = DepartureBoard(
        routeDataSource = { routeNumber -> overrides[routeNumber] ?: fixture(routeNumber) },
        clock = { now },
    )

    private fun DepartureBoard.departureOf(routeNumber: String): Departure =
        state.value.departures.single { it.routeNumber == routeNumber }

    /** 改寫 fixture 中永寧轉運站往八德方向（或另一方向）那一筆 estimate 的 JSON。 */
    private fun withYongningEstimate(
        routeNumber: String,
        towardBade: Boolean = true,
        rewrite: (String) -> String,
    ): String {
        val goBack = if (towardBade) 2 else 1
        val json = fixture(routeNumber)
        val estimate = Regex("""\{"id":9566,"goBack":$goBack,[^\]]*]""").find(json)!!.value
        val rewritten = rewrite(estimate)
        check(rewritten != estimate) { "rewrite did not change the estimate" }
        return json.replace(estimate, rewritten)
    }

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
            board.departureOf("713"),
        )
    }

    @Test
    fun `22 點時四條關注路線依發車時間排序：715 即時 5 分、713 即時 9 分、717 班表 23點11 共 71 分`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            listOf(
                Departure(routeNumber = "715", kind = DepartureKind.Realtime, minutes = 5, busPlate = "KKA-5206"),
                Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328"),
                Departure(
                    routeNumber = "717",
                    kind = DepartureKind.Scheduled,
                    minutes = 71,
                    busPlate = null,
                    scheduledTime = LocalTime.of(23, 11),
                ),
            ),
            board.state.value.departures.take(3),
        )
    }

    @Test
    fun `只取往八德方向那一筆，不取另一方向`() = runBlocking {
        val board = board(mapOf("713" to route713WithEtas(towardBade = false, etas = """[{"busId":"AAA-111","etaTime":2,"isLast":false}]""")))

        board.refresh()

        assertEquals(
            Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328"),
            board.departureOf("713"),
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
            board.departureOf("713"),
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

        assertEquals(20, board.departureOf("717").minutes)
    }

    @Test
    fun `班表發車時間表定已過但還沒發車時是 0 分`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("21:58")))

        board.refresh()

        assertEquals(0, board.departureOf("717").minutes)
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
            listOf("715" to DepartureKind.Realtime, "717" to DepartureKind.Realtime, "713" to DepartureKind.Scheduled),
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

        assertEquals(listOf("713", "715", "717"), board.state.value.departures.map { it.routeNumber })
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

        assertEquals(true, board.departureOf("713").isDepartingSoon)
        assertEquals(false, board.departureOf("715").isDepartingSoon)
    }

    @Test
    fun `班表發車時間即使是 0 分也不標示即將發車`() = runBlocking {
        val board = board(mapOf("717" to route717ScheduledAt("21:58")))

        board.refresh()

        assertEquals(false, board.departureOf("717").isDepartingSoon)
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
    fun `班表發車時間以分鐘為單位換算，不受現在時刻的秒數影響`() = runBlocking {
        val board = board(now = LocalDateTime.of(2026, 12, 10, 22, 0, 30))

        board.refresh()

        assertEquals(71, board.departureOf("717").minutes)
    }
}
