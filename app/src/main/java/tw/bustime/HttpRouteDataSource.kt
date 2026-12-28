package tw.bustime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.HttpURLConnection
import java.net.URL

/** 正式的路線資料來源：對 ebus GraphQL 送出 `route(xno)` 查詢，回傳原始 JSON（見 ADR-0001）。 */
class HttpRouteDataSource : RouteDataSource {
    override suspend fun fetch(routeNumber: String): String = postToEbus(ROUTE_QUERY, routeNumber)
}

/** 正式的班表資料來源：對 ebus GraphQL 送出 `dailySchedule(xno)` 查詢，回傳當天班表的原始 JSON。 */
class HttpTimetableDataSource : TimetableDataSource {
    override suspend fun fetch(routeNumber: String): String = postToEbus(TIMETABLE_QUERY, routeNumber)
}

private suspend fun postToEbus(query: String, routeNumber: String): String = withContext(Dispatchers.IO) {
    val body = buildJsonObject {
        put("query", query)
        putJsonObject("variables") { put("r", routeNumber.toInt()) }
    }.toString()

    val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        if (status != HttpURLConnection.HTTP_OK) error("ebus 回應 HTTP $status")
        connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    } finally {
        connection.disconnect()
    }
}

private const val ENDPOINT = "https://ebus.tycg.gov.tw/ebus/graphql"
private const val TIMEOUT_MS = 10_000
private val ROUTE_QUERY = """
    query(${'$'}r: Int!) {
      route(xno: ${'$'}r, lang: "zh") {
        stations { edges { goBack orderNo node { id name lat lon } } }
        buses { edges { node { id lat lon } } }
        estimateTimes { edges { node {
          id goBack comeTime isSuspended isConstruction isEvent isOperationDay
          etas { busId etaTime isLast }
        } } }
      }
    }
""".trimIndent()
private val TIMETABLE_QUERY = """
    query(${'$'}r: Int!) {
      dailySchedule(xno: ${'$'}r) {
        ... on DailyTimeTableConnection { edges { node { goBack scheduleTime } } }
      }
    }
""".trimIndent()
