package tw.bustime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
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
    /** 推估發車時間：再下一班 */
    Estimated,
    /** 無發車時間，原因見 [Departure.noDepartureReason] */
    NoDeparture,
    /** 抓取失敗：這條路線這次沒抓到或解析不了 */
    FetchFailed,
}

/** 無發車時間的原因。 */
enum class NoDepartureReason {
    /** 今日未營運 */
    NotOperatingToday,
    /** 末班駛離 */
    LastBusDeparted,
    /** 改道不停靠 */
    Detoured,
    /** 未發車 */
    NotYetDeparted,
}

data class Departure(
    val routeNumber: String,
    val kind: DepartureKind,
    /** 距離現在幾分鐘；無發車時間或抓取失敗時為 null。 */
    val minutes: Int?,
    /** 車牌；只有即時發車時間和推估發車時間有車牌。 */
    val busPlate: String?,
    /** 班表發車時間的表定時刻；其他類型為 null。 */
    val scheduledTime: LocalTime? = null,
    /** 即將發車：即時發車時間少於 3 分鐘。 */
    val isDepartingSoon: Boolean = false,
    /** 表定已過：班表發車時間的表定時刻已過但還沒發車（分鐘數為 0）。 */
    val isScheduledTimePassed: Boolean = false,
    /** 無發車時間的原因；有發車時間時為 null。 */
    val noDepartureReason: NoDepartureReason? = null,
)

data class DepartureBoardState(
    val departures: List<Departure> = emptyList(),
    /** 資料時間：最後一次成功更新的時刻。 */
    val dataTime: LocalDateTime? = null,
    /** 最近一次更新是否失敗（所有路線都抓取失敗）。 */
    val lastRefreshFailed: Boolean = false,
    /** 是否載入中（更新進行中）。 */
    val isLoading: Boolean = false,
) {
    /** 最快一班：發車時間距離現在最近的那一班；沒有任何發車時間時為 null。 */
    val fastest: Departure? get() = departures.firstOrNull { it.minutes != null }
}

class DepartureBoard(
    private val routeDataSource: RouteDataSource,
    private val clock: Clock,
) {
    private val _state = MutableStateFlow(DepartureBoardState(isLoading = true)) // 還沒有任何資料，等第一次更新
    val state: StateFlow<DepartureBoardState> = _state
    private val refreshing = Mutex()

    /** 更新看板；已有更新進行中時直接略過，避免較舊的結果蓋掉較新的結果。 */
    suspend fun refresh() {
        if (!refreshing.tryLock()) return
        try {
            _state.update { it.copy(isLoading = true) }
            loadDepartures()
        } finally {
            _state.update { it.copy(isLoading = false) }
            refreshing.unlock()
        }
    }

    private suspend fun loadDepartures() {
        val now = clock.now()
        val departures = WATCHED_ROUTES
            .flatMap { routeNumber -> fetchDepartures(routeNumber, now) }
            .sortedWith(
                compareBy<Departure>(
                    { it.minutes == null }, // 無發車時間排在最後
                    { it.minutes },
                    { it.kind != DepartureKind.Realtime }, // 分鐘數相同時即時排在推估和班表前面
                    { it.routeNumber },
                ),
            )
        _state.value = if (departures.all { it.kind == DepartureKind.FetchFailed }) {
            // 全部失敗：保留上一次成功的看板與資料時間，只標示更新失敗。
            _state.value.copy(lastRefreshFailed = true)
        } else {
            DepartureBoardState(departures = departures, dataTime = now)
        }
    }

    /** 抓取並判定一條路線的下一班與再下一班；抓不到或解析不了時，只有一列抓取失敗，不影響其他路線。 */
    private suspend fun fetchDepartures(routeNumber: String, now: LocalDateTime): List<Departure> =
        try {
            departuresOf(routeNumber, routeDataSource.fetch(routeNumber), now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listOf(Departure(routeNumber = routeNumber, kind = DepartureKind.FetchFailed, minutes = null, busPlate = null))
        }

    /** 解析一條路線的回應，判定下一班與再下一班；下一班不是即時發車時間時只有一列。 */
    private fun departuresOf(routeNumber: String, routeJson: String, now: LocalDateTime): List<Departure> {
        val estimates = Json.parseToJsonElement(routeJson).jsonObject
            .obj("data").obj("route").obj("estimateTimes")["edges"]!!.jsonArray
            .map { it.jsonObject.obj("node") }
        val nextDeparture = nextDepartureOf(routeNumber, estimates, now)
        if (nextDeparture.kind != DepartureKind.Realtime) return listOf(nextDeparture)
        return listOfNotNull(nextDeparture, secondDepartureOf(routeNumber, estimates, nextDeparture))
    }

    /**
     * 再下一班：八德轉運站往永寧方向那台車，推估它開到永寧後的發車時間；只在下一班是即時發車時間時判定。
     * 那台車和下一班同車牌時，表示下一班還沒開過八德轉運站，看不到後面那台車。
     * 再下一班不會比下一班先開，推估發車時間至少是下一班加 1 分。
     */
    private fun secondDepartureOf(routeNumber: String, estimates: List<JsonObject>, nextDeparture: Departure): Departure? {
        val estimate = estimates.estimateAt(BADE_STATION_ID, TOWARD_YONGNING) ?: return null
        val (busPlate, etaTime) = estimate["etas"]?.jsonArray
            ?.map { it.jsonObject["busId"]?.jsonPrimitive?.contentOrNull to it.jsonObject.int("etaTime") }
            ?.minByOrNull { (_, etaTime) -> etaTime } ?: return null
        if (busPlate == null || busPlate == nextDeparture.busPlate) return null
        return Departure(
            routeNumber = routeNumber,
            kind = DepartureKind.Estimated,
            minutes = maxOf(etaTime + BADE_TO_YONGNING_MINUTES, nextDeparture.minutes!! + 1),
            busPlate = busPlate,
        )
    }

    /** 下一班：依網站前端的發車時間判定規則，先符合者為準。 */
    private fun nextDepartureOf(routeNumber: String, estimates: List<JsonObject>, now: LocalDateTime): Departure {
        val estimate = estimates.estimateAt(YONGNING_STATION_ID, TOWARD_BADE)!!
        if (!estimate.bool("isOperationDay", default = true)) return noDeparture(routeNumber, NoDepartureReason.NotOperatingToday)
        if (estimate.bool("isSuspended")) return noDeparture(routeNumber, NoDepartureReason.LastBusDeparted)
        if (estimate.bool("isConstruction") || estimate.bool("isEvent")) {
            return noDeparture(routeNumber, NoDepartureReason.Detoured)
        }
        val etas = estimate["etas"]!!.jsonArray.map { it.jsonObject }
        val nextDeparture = etas.minByOrNull { it.int("etaTime") }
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
        // comeTime 為空字串，或不是 HH:mm（spec 未定義），都沒有任何時間資料：未發車。
        val comeTime = estimate["comeTime"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val scheduledTime = scheduledTimeOf(comeTime) ?: return noDeparture(routeNumber, NoDepartureReason.NotYetDeparted)
        val minutesFromNow = minutesFromNow(scheduledTime, now)
        return Departure(
            routeNumber = routeNumber,
            kind = DepartureKind.Scheduled,
            minutes = minutesFromNow.coerceAtLeast(0), // 表定已過時當作 0 分
            busPlate = null,
            scheduledTime = scheduledTime,
            isScheduledTimePassed = minutesFromNow < 0,
        )
    }

    private fun noDeparture(routeNumber: String, reason: NoDepartureReason) = Departure(
        routeNumber = routeNumber,
        kind = DepartureKind.NoDeparture,
        minutes = null,
        busPlate = null,
        noDepartureReason = reason,
    )

    private fun scheduledTimeOf(comeTime: String): LocalTime? =
        if (SCHEDULED_TIME_FORMAT.matches(comeTime)) LocalTime.parse(comeTime) else null

    /** 表定時刻距離現在幾分鐘，已過為負數；表定時刻比現在早超過 12 小時就視為隔天（跨午夜）。 */
    private fun minutesFromNow(scheduledTime: LocalTime, now: LocalDateTime): Int {
        val thisMinute = now.truncatedTo(ChronoUnit.MINUTES)
        val today = thisMinute.toLocalDate().atTime(scheduledTime)
        val departure = if (today.isBefore(thisMinute.minusHours(12))) today.plusDays(1) else today
        return Duration.between(thisMinute, departure).toMinutes().toInt()
    }

    /** 某站某方向那一筆 estimate；不存在時為 null。 */
    private fun List<JsonObject>.estimateAt(stationId: Int, goBack: Int): JsonObject? =
        firstOrNull { it.int("id") == stationId && it.int("goBack") == goBack }

    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int
    /** 欄位不存在或為 JSON null 時回傳 [default]。 */
    private fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
        this[key]?.jsonPrimitive?.booleanOrNull ?: default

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
        /** 八德轉運站的 station id。 */
        const val BADE_STATION_ID = 60008
        /** 往永寧方向的 goBack 值。 */
        const val TOWARD_YONGNING = 1
        /** 八德轉運站到永寧轉運站的行駛分鐘數，四條關注路線共用；暫定值，待量測。 */
        const val BADE_TO_YONGNING_MINUTES = 19
    }
}
