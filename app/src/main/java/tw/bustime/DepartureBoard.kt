package tw.bustime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 路線資料來源：輸入路線號碼，回傳 ebus `route(xno)` 查詢的原始 JSON。 */
fun interface RouteDataSource {
    suspend fun fetch(routeNumber: String): String
}

/** 班表資料來源：輸入路線號碼，回傳 ebus `dailySchedule(xno)` 查詢當天班表的原始 JSON。 */
fun interface TimetableDataSource {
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
    /** 推估發車時間：再下一班，依路上的即時車推估 */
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

/** 下一站：車輛正要到達的那一站。 */
data class NextStation(
    val name: String,
    /** 進站中：車正在這一站進站。 */
    val isArriving: Boolean = false,
    /** 車輛 GPS 到永寧轉運站的直線距離，取到 10 公尺；只有即將發車或這一站就是永寧轉運站，且上游有這台車的 GPS 時才有。 */
    val distanceToYongningMeters: Int? = null,
)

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
    /** 下一站；只有即時發車時間和推估發車時間有下一站。 */
    val nextStation: NextStation? = null,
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
    private val timetableDataSource: TimetableDataSource,
    private val clock: Clock,
) {
    private val _state = MutableStateFlow(DepartureBoardState(isLoading = true)) // 還沒有任何資料，等第一次更新
    val state: StateFlow<DepartureBoardState> = _state
    private val refreshing = Mutex()
    /** 各路線當天的班表（起點發車時刻），同一天只抓一次。 */
    private val timetables = mutableMapOf<String, Pair<LocalDate, List<LocalTime>>>()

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
            .sortDepartingSoonByDistance()
        _state.value = if (departures.all { it.kind == DepartureKind.FetchFailed }) {
            // 全部失敗：保留上一次成功的看板與資料時間，只標示更新失敗。
            _state.value.copy(lastRefreshFailed = true)
        } else {
            DepartureBoardState(departures = departures, dataTime = now)
        }
    }

    /** 即將發車的班次之間改依到永寧轉運站的距離由近到遠排，沒有距離的排在後面；其他班次的位置不變。 */
    private fun List<Departure>.sortDepartingSoonByDistance(): List<Departure> {
        val byDistance = filter { it.isDepartingSoon }
            .sortedBy { it.nextStation?.distanceToYongningMeters ?: Int.MAX_VALUE }
            .iterator()
        return map { if (it.isDepartingSoon) byDistance.next() else it }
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

    /** 解析一條路線的回應，判定下一班與再下一班；未發車時兩班都用班表推算。 */
    private suspend fun departuresOf(routeNumber: String, routeJson: String, now: LocalDateTime): List<Departure> {
        val route = Json.parseToJsonElement(routeJson).jsonObject.obj("data").obj("route")
        val estimates = route.obj("estimateTimes")["edges"]!!.jsonArray.map { it.jsonObject.obj("node") }
        val nextDeparture = nextDepartureOf(routeNumber, estimates, now)
        val towardYongning = estimatesTowardYongning(route, estimates)
        val departures = when {
            nextDeparture.isStale(now) -> departuresByTimetable(routeNumber, now).take(2).ifEmpty {
                val lastRunLeft = towardYongning.firstOrNull()?.bool("isSuspended") ?: false
                listOf(noDeparture(routeNumber, if (lastRunLeft) NoDepartureReason.LastBusDeparted else NoDepartureReason.NotYetDeparted))
            }
            nextDeparture.kind == DepartureKind.Realtime -> listOfNotNull(
                nextDeparture,
                estimatedSecondDepartureOf(routeNumber, towardYongning, nextDeparture)
                    ?: scheduledSecondDepartureOf(routeNumber, towardYongning, nextDeparture, now),
            )
            nextDeparture.kind == DepartureKind.Scheduled -> {
                // 下一班就是起點那一筆的班次，再下一班是班表上的後一個班次。
                val nextRun = towardYongning.firstOrNull()?.comeTime()
                listOfNotNull(nextDeparture, nextRun?.let { run -> departuresByTimetable(routeNumber, now) { it > run }.firstOrNull() })
            }
            else ->
                if (nextDeparture.noDepartureReason == NoDepartureReason.NotYetDeparted) {
                    departuresByTimetable(routeNumber, now).take(2).ifEmpty { listOf(nextDeparture) }
                } else {
                    listOf(nextDeparture)
                }
        }
        return departures.map { departure ->
            departure.busPlate?.let { busPlate ->
                departure.copy(nextStation = nextStationOf(busPlate, departure.isDepartingSoon, route, estimates))
            } ?: departure
        }
    }

    /** 表定時刻已過太久、路上又沒有即時車：那班車開走後上游仍留著舊的表定時刻，不能再當成下一班。 */
    private fun Departure.isStale(now: LocalDateTime): Boolean =
        scheduledTime != null && minutesFromNow(scheduledTime, now) < -STALE_SCHEDULE_MINUTES

    /** 某台車的 GPS 到永寧轉運站的直線距離（公尺，取到 10 公尺）；缺少任一座標時為 null。 */
    private fun distanceToYongningOf(busPlate: String, route: JsonObject): Int? {
        val bus = route.nodes("buses").firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == busPlate } ?: return null
        val yongning = route.nodes("stations").firstOrNull { it.int("id") == YONGNING_STATION_ID } ?: return null
        val busLat = bus.double("lat") ?: return null
        val busLon = bus.double("lon") ?: return null
        val yongningLat = yongning.double("lat") ?: return null
        val yongningLon = yongning.double("lon") ?: return null
        // 車離永寧只有十幾公里以內，把地表當平面算就夠準。
        val north = Math.toRadians(busLat - yongningLat) * EARTH_RADIUS_METERS
        val east = Math.toRadians(busLon - yongningLon) * EARTH_RADIUS_METERS * cos(Math.toRadians(yongningLat))
        return (hypot(north, east) / 10).roundToInt() * 10
    }

    /** 某台車的下一站：先往永寧方向、再往八德方向依站序找，第一個最早到的車就是這台車的站。即將發車或下一站是永寧轉運站時附上距離。 */
    private fun nextStationOf(busPlate: String, isDepartingSoon: Boolean, route: JsonObject, estimates: List<JsonObject>): NextStation? =
        route.obj("stations")["edges"]!!.jsonArray.map { it.jsonObject }
            .sortedWith(compareBy({ it.int("goBack") != TOWARD_YONGNING }, { it.int("orderNo") }))
            .firstNotNullOfOrNull { station ->
                estimates.estimateAt(station.obj("node").int("id"), station.int("goBack"))
                    ?.takeIf { it.firstEta()?.first == busPlate }
                    ?.let { estimate ->
                        val showsDistance = isDepartingSoon || station.obj("node").int("id") == YONGNING_STATION_ID
                        NextStation(
                            name = station.obj("node")["name"]!!.jsonPrimitive.content,
                            isArriving = estimate["comeTime"]?.jsonPrimitive?.contentOrNull == ARRIVING,
                            distanceToYongningMeters = if (showsDistance) distanceToYongningOf(busPlate, route) else null,
                        )
                    }
            }

    /** 往永寧方向從起點到八德轉運站的各站 estimate，依站序排列；八德轉運站沒有 estimate 時為空。 */
    private fun estimatesTowardYongning(route: JsonObject, estimates: List<JsonObject>): List<JsonObject> {
        val stationIds = route.obj("stations")["edges"]!!.jsonArray.map { it.jsonObject }
            .filter { it.int("goBack") == TOWARD_YONGNING }
            .sortedBy { it.int("orderNo") }
            .map { it.obj("node").int("id") }
        val upToBade = stationIds.take(stationIds.indexOf(BADE_STATION_ID) + 1)
        if (estimates.estimateAt(BADE_STATION_ID, TOWARD_YONGNING) == null) return emptyList()
        return upToBade.mapNotNull { estimates.estimateAt(it, TOWARD_YONGNING) }
    }

    /**
     * 再下一班（推估）：往永寧方向上，下一班後面最接近八德轉運站的那台即時車；八德轉運站沒有即時車時為 null。
     * 下一班還沒開過八德轉運站時，後面那台車要往上游找，它到八德的剩餘時間借用下一班走同一段路的時間。
     * 再下一班不會比下一班先開，推估發車時間至少是下一班加 1 分。
     */
    private fun estimatedSecondDepartureOf(
        routeNumber: String,
        towardYongning: List<JsonObject>,
        nextDeparture: Departure,
    ): Departure? {
        val badeEta = towardYongning.lastOrNull()?.firstEta() ?: return null
        val etas = towardYongning.mapNotNull { it.firstEta() }
        val index = etas.indexOfLast { (busPlate, _) -> busPlate != nextDeparture.busPlate }
        if (index < 0) return null
        val (busPlate, etaTime) = etas[index]
        val remaining = if (index == etas.lastIndex) 0 else badeEta.second - etas[index + 1].second
        return Departure(
            routeNumber = routeNumber,
            kind = DepartureKind.Estimated,
            minutes = maxOf(etaTime + remaining + BADE_TO_YONGNING_MINUTES, nextDeparture.minutes!! + 1),
            busPlate = busPlate,
        )
    }

    /** 再下一班（班表）：路上沒有後面的即時車時，用八德轉運站的班表時刻推算；八德沒有班表時刻時用當天班表。 */
    private suspend fun scheduledSecondDepartureOf(
        routeNumber: String,
        towardYongning: List<JsonObject>,
        nextDeparture: Departure,
        now: LocalDateTime,
    ): Departure? {
        val badeTime = towardYongning.lastOrNull()?.takeIf { it.firstEta() == null }?.comeTime()
        val candidates = if (badeTime != null) {
            listOf(scheduledDeparture(routeNumber, badeTime.plusMinutes(BADE_TO_YONGNING_MINUTES.toLong()), now))
        } else {
            departuresByTimetable(routeNumber, now)
        }
        return candidates.firstOrNull { it.minutes!! > nextDeparture.minutes!! }
    }

    /** 當天班表上還沒從起點發車、且符合 [runFilter] 的班次，換算成從永寧轉運站發車的時間。 */
    private suspend fun departuresByTimetable(
        routeNumber: String,
        now: LocalDateTime,
        runFilter: (LocalTime) -> Boolean = { true },
    ): List<Departure> {
        val thisMinute = now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)
        val minutesToYongning = ORIGIN_TO_BADE_MINUTES.getValue(routeNumber) + BADE_TO_YONGNING_MINUTES
        return timetableOf(routeNumber, now.toLocalDate())
            .filter { it >= thisMinute && runFilter(it) }
            .map { scheduledDeparture(routeNumber, it.plusMinutes(minutesToYongning.toLong()), now) }
    }

    /** 當天班表的起點發車時刻，由早到晚；抓不到或解析不了時為空，下次更新再試。 */
    private suspend fun timetableOf(routeNumber: String, date: LocalDate): List<LocalTime> {
        timetables[routeNumber]?.let { (cachedDate, runs) -> if (cachedDate == date) return runs }
        return try {
            Json.parseToJsonElement(timetableDataSource.fetch(routeNumber)).jsonObject
                .obj("data").obj("dailySchedule")["edges"]!!.jsonArray
                .map { it.jsonObject.obj("node") }
                .filter { it.int("goBack") == TOWARD_YONGNING }
                .mapNotNull { scheduledTimeOf(it["scheduleTime"]!!.jsonPrimitive.content) }
                .sorted()
                .also { timetables[routeNumber] = date to it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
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
        val scheduledTime = estimate.comeTime() ?: return noDeparture(routeNumber, NoDepartureReason.NotYetDeparted)
        return scheduledDeparture(routeNumber, scheduledTime, now)
    }

    private fun scheduledDeparture(routeNumber: String, scheduledTime: LocalTime, now: LocalDateTime): Departure {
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

    /** 這一站最早到的即時車（車牌與分鐘數）；沒有即時車或缺少車牌時為 null。 */
    private fun JsonObject.firstEta(): Pair<String, Int>? {
        val eta = this["etas"]?.jsonArray?.map { it.jsonObject }?.minByOrNull { it.int("etaTime") } ?: return null
        val busPlate = eta["busId"]?.jsonPrimitive?.contentOrNull ?: return null
        return busPlate to eta.int("etaTime")
    }

    /** 這一站的班表時刻；`comeTime` 不是 HH:mm 時為 null。 */
    private fun JsonObject.comeTime(): LocalTime? = scheduledTimeOf(this["comeTime"]?.jsonPrimitive?.contentOrNull.orEmpty())

    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    /** 某個 connection 的所有 node；上游沒給或給 null 的部分略過。 */
    private fun JsonObject.nodes(key: String): List<JsonObject> =
        ((this[key] as? JsonObject)?.get("edges") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("node") as? JsonObject }
    private fun JsonObject.double(key: String): Double? = this[key]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int
    /** 欄位不存在或為 JSON null 時回傳 [default]。 */
    private fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
        this[key]?.jsonPrimitive?.booleanOrNull ?: default

    private companion object {
        /** 關注路線。 */
        val WATCHED_ROUTES = listOf("713", "715", "716", "717")
        /** 班表發車時間的 `comeTime` 格式 HH:mm。 */
        val SCHEDULED_TIME_FORMAT = Regex("""\d{2}:\d{2}""")
        /** 車正在進站時的 `comeTime`；「即將進站」會同時出現在連續好幾站，不算進站中。 */
        const val ARRIVING = "進站中"
        /** 即時發車時間少於這個分鐘數時標示即將發車。 */
        const val DEPARTING_SOON_MINUTES = 3
        /** 表定時刻已過超過這個分鐘數就不再當成下一班。 */
        const val STALE_SCHEDULE_MINUTES = 10
        const val EARTH_RADIUS_METERS = 6_371_000.0
        /** 永寧轉運站的 station id。 */
        const val YONGNING_STATION_ID = 9566
        /** 往八德方向的 goBack 值。 */
        const val TOWARD_BADE = 2
        /** 八德轉運站的 station id。 */
        const val BADE_STATION_ID = 60008
        /** 往永寧方向的 goBack 值。 */
        const val TOWARD_YONGNING = 1
        /** 八德轉運站到永寧轉運站的行駛分鐘數，四條關注路線共用；暫定值，待量測。 */
        const val BADE_TO_YONGNING_MINUTES = 24
        /** 各路線從往永寧方向的起點到八德轉運站的行駛分鐘數；取自 2026-12-28 傍晚的 ebus 即時 ETA，離峰可能較短。 */
        val ORIGIN_TO_BADE_MINUTES = mapOf("713" to 32, "715" to 33, "716" to 0, "717" to 44)
    }
}
