package tw.bustime

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                LaunchedEffect(viewModel, lifecycle) { viewModel.autoRefreshWhileStarted(lifecycle) }
                val state by viewModel.state.collectAsStateWithLifecycle()
                DepartureBoardScreen(state, onRefresh = viewModel::refresh)
            }
        }
    }

    private companion object {
        val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DepartureBoardScreen(state: DepartureBoardState, onRefresh: () -> Job) {
    // 只有使用者下拉時才顯示下拉的轉圈，直到這次下拉處理完畢；每 30 秒的自動更新不顯示。
    var pulling by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Scaffold { innerPadding ->
        PullToRefreshBox(
            isRefreshing = pulling,
            onRefresh = {
                pulling = true
                scope.launch {
                    try {
                        onRefresh().join()
                    } finally {
                        pulling = false
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DataTimeLine(state)
                if (state.departures.isEmpty()) {
                    when {
                        state.isLoading -> Text("載入中…", style = MaterialTheme.typography.titleLarge)
                        state.lastRefreshFailed -> Text(
                            text = "無法取得發車時間，請下拉重試",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                state.fastest?.let { FastestDeparture(it) }
                state.departures.forEach { departure ->
                    Text(
                        text = listOfNotNull(departure.routeNumber, departure.timeText(), departure.busPlate, departure.kindText())
                            .joinToString("　"),
                        style = MaterialTheme.typography.titleLarge,
                        // 無發車時間與抓取失敗的列以灰色低調呈現。
                        color = if (departure.minutes == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        } else {
                            Color.Unspecified
                        },
                    )
                }
            }
        }
    }
}

/** 資料時間（最後一次成功更新的時刻），更新失敗時一併標示。 */
@Composable
private fun DataTimeLine(state: DepartureBoardState) {
    val dataTime = state.dataTime?.let { "資料時間 ${it.format(HOUR_MINUTE_SECOND)}" }
    val failed = if (state.lastRefreshFailed) "更新失敗" else null
    val text = listOfNotNull(dataTime, failed).joinToString("　")
    if (text.isNotEmpty()) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.lastRefreshFailed) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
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
private val HOUR_MINUTE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun Departure.timeText(): String? = when (kind) {
    DepartureKind.Realtime -> if (isDepartingSoon) "即將發車" else "$minutes 分"
    DepartureKind.Scheduled ->
        "${scheduledTime?.format(HOUR_MINUTE)}（${if (isScheduledTimePassed) "表定已過" else "$minutes 分"}）"
    DepartureKind.NoDeparture -> noDepartureReason?.text()
    DepartureKind.FetchFailed -> "更新失敗"
}

private fun Departure.kindText(): String? = when (kind) {
    DepartureKind.Realtime -> "即時"
    DepartureKind.Scheduled -> "班表"
    DepartureKind.NoDeparture -> null
    DepartureKind.FetchFailed -> null
}

private fun NoDepartureReason.text(): String = when (this) {
    NoDepartureReason.NotOperatingToday -> "今日未營運"
    NoDepartureReason.LastBusDeparted -> "末班駛離"
    NoDepartureReason.Detoured -> "改道不停靠"
    NoDepartureReason.NotYetDeparted -> "未發車"
}
