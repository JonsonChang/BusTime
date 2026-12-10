package tw.bustime

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class DepartureBoardViewModel(private val board: DepartureBoard) : ViewModel() {

    val state: StateFlow<DepartureBoardState> = board.state

    /** 下拉更新；回傳的 Job 結束時表示這次下拉處理完畢。 */
    fun refresh(): Job = viewModelScope.launch { board.refresh() }

    /** 畫面在前景（lifecycle STARTED）時每 30 秒更新一次，切到背景就停止，回到前景時立刻更新。 */
    suspend fun autoRefreshWhileStarted(lifecycle: Lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                board.refresh()
                delay(AUTO_REFRESH_INTERVAL_MS)
            }
        }
    }

    private companion object {
        const val AUTO_REFRESH_INTERVAL_MS = 30_000L
    }
}
