package tw.bustime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** 路線資料來源：輸入路線號碼，回傳 ebus `route(xno)` 查詢的原始 JSON。 */
fun interface RouteDataSource {
    suspend fun fetch(routeNumber: String): String
}

/** 時鐘：提供現在時刻。 */
fun interface Clock {
    fun now(): LocalDateTime
}

enum class DepartureKind {
    /** 即時發車時間 */
    Realtime,
    /** 班表發車時間 */
    Scheduled,
}

data class Departure(
    val routeNumber: String,
    val kind: DepartureKind,
    val minutes: Int,
    /** 車牌；班表發車時間沒有車牌。 */
    val busPlate: String?,
    /** 班表發車時間的表定時刻；即時發車時間為 null。 */
    val scheduledTime: LocalTime? = null,
    /** 即將發車：即時發車時間少於 3 分鐘。 */
    val isDepartingSoon: Boolean = false,
)

data class DepartureBoardState(
    val departures: List<Departure> = emptyList(),
    /** 資料時間：最後一次成功更新的時刻。 */
    val dataTime: LocalDateTime? = null,
) {
    /** 最快一班：發車時間距離現在最近的那一班。 */
    val fastest: Departure? get() = departures.firstOrNull()
}

class DepartureBoard(
    private val routeDataSource: RouteDataSource,
    private val clock: Clock,
) {
    private val _state = MutableStateFlow(DepartureBoardState())
    val state: StateFlow<DepartureBoardState> = _state

    suspend fun refresh() {
        val now = clock.now()
        val departures = WATCHED_ROUTES
            .mapNotNull { routeNumber -> departureOf(routeNumber, routeDataSource.fetch(routeNumber), now) }
            .sortedWith(
                compareBy<Departure>(
                    { it.minutes },
                    { it.kind != DepartureKind.Realtime }, // 分鐘數相同時即時排在班表前面
                    { it.routeNumber },
                ),
            )
        _state.value = DepartureBoardState(departures = departures, dataTime = now)
    }

    /** 回傳這條路線的發車時間；給不出發車時間時回傳 null（原因留給 03 判定）。 */
    private fun departureOf(routeNumber: String, routeJson: String, now: LocalDateTime): Departure? {
        val estimate = Json.parseToJsonElement(routeJson).jsonObject
            .obj("data").obj("route").obj("estimateTimes")["edges"]!!.jsonArray
            .map { it.jsonObject.obj("node") }
            .first { it.int("id") == YONGNING_STATION_ID && it.int("goBack") == TOWARD_BADE }
        val nextDeparture = estimate["etas"]!!.jsonArray
            .map { it.jsonObject }
            .minByOrNull { it.int("etaTime") }
        if (nextDeparture != null) {
            val minutes = nextDeparture.int("etaTime")
            return Departure(
                routeNumber = routeNumber,
                kind = DepartureKind.Realtime,
                minutes = minutes,
                busPlate = nextDeparture["busId"]!!.jsonPrimitive.content,
                isDepartingSoon = minutes < DEPARTING_SOON_MINUTES,
            )
        }
        val scheduledTime = scheduledTimeOf(estimate["comeTime"]!!.jsonPrimitive.content) ?: return null
        return Departure(
            routeNumber = routeNumber,
            kind = DepartureKind.Scheduled,
            minutes = minutesUntil(scheduledTime, now),
            busPlate = null,
            scheduledTime = scheduledTime,
        )
    }

    private fun scheduledTimeOf(comeTime: String): LocalTime? =
        if (SCHEDULED_TIME_FORMAT.matches(comeTime)) LocalTime.parse(comeTime) else null

    /** 表定時刻比現在早超過 12 小時就視為隔天（跨午夜）；只早一點點就當作 0 分（表定已過）。 */
    private fun minutesUntil(scheduledTime: LocalTime, now: LocalDateTime): Int {
        val thisMinute = now.truncatedTo(ChronoUnit.MINUTES)
        val today = thisMinute.toLocalDate().atTime(scheduledTime)
        val departure = if (today.isBefore(thisMinute.minusHours(12))) today.plusDays(1) else today
        return Duration.between(thisMinute, departure).toMinutes().toInt().coerceAtLeast(0)
    }

    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int

    private companion object {
        /** 關注路線。 */
        val WATCHED_ROUTES = listOf("713", "715", "716", "717")
        /** 班表發車時間的 `comeTime` 格式 HH:mm。 */
        val SCHEDULED_TIME_FORMAT = Regex("""\d{2}:\d{2}""")
        /** 即時發車時間少於這個分鐘數時標示即將發車。 */
        const val DEPARTING_SOON_MINUTES = 3
        /** 永寧轉運站的 station id。 */
        const val YONGNING_STATION_ID = 9566
        /** 往八德方向的 goBack 值。 */
        const val TOWARD_BADE = 2
    }
}
