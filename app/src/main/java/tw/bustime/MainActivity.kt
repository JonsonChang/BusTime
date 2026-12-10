package tw.bustime

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                val viewModel = viewModel {
                    DepartureBoardViewModel(
                        DepartureBoard(
                            routeDataSource = HttpRouteDataSource(),
                            clock = { LocalDateTime.now(TAIPEI) },
                        ),
                    )
                }
                val state by viewModel.state.collectAsStateWithLifecycle()
                DepartureBoardScreen(state)
            }
        }
    }

    private companion object {
        val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
    }
}

@Composable
private fun DepartureBoardScreen(state: DepartureBoardState) {
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.fastest?.let { FastestDeparture(it) }
            state.departures.forEach { departure ->
                if (departure.kind == DepartureKind.NoDeparture) {
                    // 無發車時間：顯示原因，以灰色低調呈現。
                    Text(
                        text = "${departure.routeNumber}　${departure.noDepartureReason?.text()}",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                } else {
                    Text(
                        text = listOfNotNull(departure.routeNumber, departure.timeText(), departure.busPlate, departure.kindText())
                            .joinToString("　"),
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            }
        }
    }
}

/** 最快一班放大顯示，有車牌時一起顯示。 */
@Composable
private fun FastestDeparture(departure: Departure) {
    Column(modifier = Modifier.padding(bottom = 16.dp)) {
        Text(text = "最快一班", style = MaterialTheme.typography.labelLarge)
        Text(
            text = "${departure.routeNumber}　${departure.timeText()}",
            style = MaterialTheme.typography.displayMedium,
        )
        Text(
            text = listOfNotNull(departure.busPlate, departure.kindText()).joinToString("　"),
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

private val HOUR_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun Departure.timeText(): String = when (kind) {
    DepartureKind.Realtime -> if (isDepartingSoon) "即將發車" else "$minutes 分"
    DepartureKind.Scheduled -> "${scheduledTime?.format(HOUR_MINUTE)}（$minutes 分）"
    DepartureKind.NoDeparture -> noDepartureReason?.text().orEmpty()
}

private fun Departure.kindText(): String = when (kind) {
    DepartureKind.Realtime -> "即時"
    DepartureKind.Scheduled -> "班表"
    DepartureKind.NoDeparture -> "無發車時間"
}

private fun NoDepartureReason.text(): String = when (this) {
    NoDepartureReason.NotOperatingToday -> "今日未營運"
    NoDepartureReason.LastBusDeparted -> "末班駛離"
    NoDepartureReason.Detoured -> "改道不停靠"
    NoDepartureReason.NotYetDeparted -> "未發車"
}
