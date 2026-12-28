package tw.bustime

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
            BusTimeTheme {
                val viewModel = viewModel {
                    DepartureBoardViewModel(
                        DepartureBoard(
                            routeDataSource = HttpRouteDataSource(),
                            timetableDataSource = HttpTimetableDataSource(),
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
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Header(state)
                if (state.departures.isEmpty()) {
                    when {
                        state.isLoading -> LoadingMessage()
                        state.lastRefreshFailed -> ErrorBanner("無法取得發車時間，請下拉重試")
                    }
                }
                state.fastest?.let { FastestDepartureCard(it) }
                state.departures.forEach { DepartureRow(it) }
            }
        }
    }
}

/** 站名與資料時間（最後一次成功更新的時刻），更新失敗時一併標示。 */
@Composable
private fun Header(state: DepartureBoardState) {
    Column(modifier = Modifier.padding(bottom = 4.dp)) {
        Text(
            text = "永寧轉運站",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "往八德轉運站",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val dataTime = state.dataTime?.let { "資料時間 ${it.format(HOUR_MINUTE_SECOND)}" }
        val failed = if (state.lastRefreshFailed) "更新失敗" else null
        val text = listOfNotNull(dataTime, failed).joinToString("　")
        if (text.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Pill(
                text = text,
                container = if (state.lastRefreshFailed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainer,
                content = if (state.lastRefreshFailed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LoadingMessage() {
    Row(
        modifier = Modifier.padding(vertical = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
        Spacer(Modifier.width(12.dp))
        Text("載入中…", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun ErrorBanner(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
    }
}

/** 最快一班放大顯示，有車牌和下一站時一起顯示。 */
@Composable
private fun FastestDepartureCard(departure: Departure) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(28.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Text(text = "最快一班", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                RouteBadge(departure.routeNumber, size = 64.dp, emphasized = true)
                Spacer(Modifier.width(20.dp))
                TimeText(departure, large = true)
            }
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                KindChip(departure)
                departure.busPlate?.let {
                    Spacer(Modifier.width(8.dp))
                    Text(text = it, style = MaterialTheme.typography.titleMedium)
                }
            }
            departure.nextStation?.let {
                Spacer(Modifier.height(8.dp))
                Text(text = it.text(), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun DepartureRow(departure: Departure) {
    // 無發車時間與抓取失敗的列以淡化低調呈現。
    val dimmed = departure.minutes == null
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .alpha(if (dimmed) 0.55f else 1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RouteBadge(departure.routeNumber, size = 48.dp, emphasized = !dimmed)
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                KindChip(departure)
                departure.busPlate?.let {
                    Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                departure.nextStation?.let {
                    Text(
                        text = it.text(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (it.distanceToYongningMeters != null) 2 else 1, // 放不下時換行，不截掉距離
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TimeText(departure, large = false)
        }
    }
}

@Composable
private fun RouteBadge(routeNumber: String, size: Dp, emphasized: Boolean) {
    Surface(
        color = if (emphasized) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (emphasized) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(size / 3),
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = routeNumber,
                style = if (size > 56.dp) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/** 主要時間（分鐘數、班表時刻或無發車原因）加上補充說明。 */
@Composable
private fun TimeText(departure: Departure, large: Boolean) {
    val main = departure.mainTimeText() ?: return
    val unit = departure.timeUnit()
    val note = departure.timeNote()
    val isNumber = departure.minutes != null && !departure.isDepartingSoon
    val mainStyle = when {
        !isNumber -> if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium
        large -> MaterialTheme.typography.displayMedium
        else -> MaterialTheme.typography.headlineMedium
    }
    Column(horizontalAlignment = if (large) Alignment.Start else Alignment.End) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(text = main, style = mainStyle, fontWeight = FontWeight.Bold)
            unit?.let {
                Spacer(Modifier.width(4.dp))
                Text(
                    text = it,
                    style = if (large) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = if (large) 8.dp else 4.dp),
                )
            }
        }
        note?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.7f))
        }
    }
}

/** 「即時」用主色、「班表」用中性色、「推估」用第三色；無發車時間與抓取失敗不顯示。 */
@Composable
private fun KindChip(departure: Departure) {
    when (departure.kind) {
        DepartureKind.Realtime -> Pill("即時", MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
        DepartureKind.Scheduled -> Pill("班表", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        DepartureKind.Estimated -> Pill("推估", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        DepartureKind.NoDeparture, DepartureKind.FetchFailed -> Unit
    }
}

@Composable
private fun Pill(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = RoundedCornerShape(50)) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

private val HOUR_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val HOUR_MINUTE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun Departure.mainTimeText(): String? = when (kind) {
    DepartureKind.Realtime -> if (isDepartingSoon) "即將發車" else "$minutes"
    DepartureKind.Scheduled -> scheduledTime?.format(HOUR_MINUTE)
    DepartureKind.Estimated -> "$minutes"
    DepartureKind.NoDeparture -> noDepartureReason?.text()
    DepartureKind.FetchFailed -> "更新失敗"
}

private fun Departure.timeUnit(): String? =
    if ((kind == DepartureKind.Realtime || kind == DepartureKind.Estimated) && !isDepartingSoon) "分" else null

private fun Departure.timeNote(): String? =
    if (kind == DepartureKind.Scheduled) (if (isScheduledTimePassed) "表定已過" else "$minutes 分") else null

private fun NextStation.text(): String = when {
    distanceToYongningMeters != null -> (if (isArriving) "$name 進站中" else name) + " · 約 ${"%.2f".format(distanceToYongningMeters / 1000.0)} 公里"
    isArriving -> "$name 進站中"
    else -> "下一站 $name"
}

private fun NoDepartureReason.text(): String = when (this) {
    NoDepartureReason.NotOperatingToday -> "今日未營運"
    NoDepartureReason.LastBusDeparted -> "末班駛離"
    NoDepartureReason.Detoured -> "改道不停靠"
    NoDepartureReason.NotYetDeparted -> "未發車"
}
