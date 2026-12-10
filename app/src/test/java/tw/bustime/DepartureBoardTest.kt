package tw.bustime

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime

class DepartureBoardTest {

    private val tenPm = LocalDateTime.of(2026, 12, 10, 22, 0)

    private fun fixture(routeNumber: String): String =
        javaClass.getResource("/route-$routeNumber.json")!!.readText()

    private fun board(route713Json: String = fixture("713")): DepartureBoard = DepartureBoard(
        routeDataSource = { routeNumber ->
            check(routeNumber == "713") { "unexpected route $routeNumber" }
            route713Json
        },
        clock = { tenPm },
    )

    /** 把 fixture 中永寧轉運站往八德方向（或另一方向）那一筆的 `etas` 換成指定內容。 */
    private fun route713WithEtas(towardBade: Boolean, etas: String): String {
        val goBack = if (towardBade) 2 else 1
        val original = """{"id":9566,"goBack":$goBack,"comeTime":"9\u5206","isSuspended":false,"isOperationDay":true,"etas":[{"busId":"FAB-328","etaTime":9,"isLast":false}]}"""
        val json = fixture("713")
        check(original in json) { "fixture changed" }
        return json.replace(
            original,
            """{"id":9566,"goBack":$goBack,"comeTime":"9\u5206","isSuspended":false,"isOperationDay":true,"etas":$etas}""",
        )
    }

    @Test
    fun `713 往八德方向在永寧轉運站的即時發車時間是 9 分、車牌 FAB-328`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(
            listOf(Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328")),
            board.state.value.departures,
        )
    }

    @Test
    fun `只取往八德方向那一筆，不取另一方向`() = runBlocking {
        val board = board(route713WithEtas(towardBade = false, etas = """[{"busId":"AAA-111","etaTime":2,"isLast":false}]"""))

        board.refresh()

        assertEquals(
            listOf(Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 9, busPlate = "FAB-328")),
            board.state.value.departures,
        )
    }

    @Test
    fun `有多筆 etas 時即時發車時間取最小的 etaTime，車牌取同一筆`() = runBlocking {
        val board = board(
            route713WithEtas(
                towardBade = true,
                etas = """[{"busId":"BBB-222","etaTime":25,"isLast":false},{"busId":"CCC-333","etaTime":12,"isLast":false},{"busId":"DDD-444","etaTime":40,"isLast":true}]""",
            ),
        )

        board.refresh()

        assertEquals(
            listOf(Departure(routeNumber = "713", kind = DepartureKind.Realtime, minutes = 12, busPlate = "CCC-333")),
            board.state.value.departures,
        )
    }

    @Test
    fun `更新成功後資料時間是時鐘的現在時刻`() = runBlocking {
        val board = board()

        board.refresh()

        assertEquals(tenPm, board.state.value.dataTime)
    }
}
