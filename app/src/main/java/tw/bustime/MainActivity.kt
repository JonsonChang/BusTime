package tw.bustime

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
        ) {
            state.departures.forEach { departure ->
                Text(
                    text = departure.displayText(),
                    style = MaterialTheme.typography.headlineMedium,
                )
            }
        }
    }
}

private fun Departure.displayText(): String = when (kind) {
    DepartureKind.Realtime -> listOfNotNull(routeNumber, "$minutes 分", busPlate, "即時").joinToString("　")
}
