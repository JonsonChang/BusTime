package tw.bustime

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class DepartureBoardViewModel(private val board: DepartureBoard) : ViewModel() {

    val state: StateFlow<DepartureBoardState> = board.state

    init {
        viewModelScope.launch { board.refresh() }
    }
}
