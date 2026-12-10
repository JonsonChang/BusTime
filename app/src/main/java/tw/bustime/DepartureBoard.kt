package tw.bustime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDateTime

/** 路線資料來源：輸入路線號碼，回傳 ebus `route(xno)` 查詢的原始 JSON。 */
fun interface RouteDataSource {
    suspend fun fetch(routeNumber: String): String
}

/** 時鐘：提供現在時刻。 */
fun interface Clock {
    fun now(): LocalDateTime
}

enum class DepartureKind { Realtime }

data class Departure(
    val routeNumber: String,
    val kind: DepartureKind,
    val minutes: Int,
    val busPlate: String,
)

data class DepartureBoardState(
    val departures: List<Departure> = emptyList(),
    /** 資料時間：最後一次成功更新的時刻。 */
    val dataTime: LocalDateTime? = null,
)

class DepartureBoard(
    private val routeDataSource: RouteDataSource,
    private val clock: Clock,
) {
    private val _state = MutableStateFlow(DepartureBoardState())
    val state: StateFlow<DepartureBoardState> = _state

    suspend fun refresh() {
        val departure = departureOf(WATCHED_ROUTE, routeDataSource.fetch(WATCHED_ROUTE))
        _state.value = DepartureBoardState(departures = listOf(departure), dataTime = clock.now())
    }

    private fun departureOf(routeNumber: String, routeJson: String): Departure {
        val estimate = Json.parseToJsonElement(routeJson).jsonObject
            .obj("data").obj("route").obj("estimateTimes")["edges"]!!.jsonArray
            .map { it.jsonObject.obj("node") }
            .first { it.int("id") == YONGNING_STATION_ID && it.int("goBack") == TOWARD_BADE }
        val nextDeparture = estimate["etas"]!!.jsonArray
            .map { it.jsonObject }
            .minBy { it.int("etaTime") }
        return Departure(
            routeNumber = routeNumber,
            kind = DepartureKind.Realtime,
            minutes = nextDeparture.int("etaTime"),
            busPlate = nextDeparture["busId"]!!.jsonPrimitive.content,
        )
    }

    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private companion object {
        const val WATCHED_ROUTE = "713"
        /** 永寧轉運站的 station id。 */
        const val YONGNING_STATION_ID = 9566
        /** 往八德方向的 goBack 值。 */
        const val TOWARD_BADE = 2
    }
}
