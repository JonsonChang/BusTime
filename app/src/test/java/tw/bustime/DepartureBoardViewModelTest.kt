package tw.bustime

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class DepartureBoardViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    /** 每次更新會對四條關注路線各抓一次；這裡只數 713 被抓了幾次，等於更新次數。 */
    private var refreshCount = 0

    private val viewModel = DepartureBoardViewModel(
        DepartureBoard(
            routeDataSource = { routeNumber ->
                if (routeNumber == "713") refreshCount++
                javaClass.getResource("/route-$routeNumber.json")!!.readText()
            },
            timetableDataSource = { error("no timetable") },
            clock = { LocalDateTime.of(2026, 12, 10, 22, 0) },
        ),
    )

    private val lifecycleOwner = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
    }
    private val lifecycle get() = lifecycleOwner.lifecycle

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.moveTo(state: Lifecycle.State) {
        lifecycle.currentState = state
        runCurrent()
    }

    @Test
    fun `畫面在前景時立刻更新一次，之後每 30 秒更新一次`() = runTest(dispatcher) {
        moveTo(Lifecycle.State.STARTED)
        val autoRefresh = launch { viewModel.autoRefreshWhileStarted(lifecycle) }
        runCurrent()
        assertEquals(1, refreshCount)

        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(1, refreshCount)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, refreshCount)

        autoRefresh.cancel()
    }

    @Test
    fun `切到背景就停止自動更新，回到前景時立刻更新`() = runTest(dispatcher) {
        moveTo(Lifecycle.State.STARTED)
        val autoRefresh = launch { viewModel.autoRefreshWhileStarted(lifecycle) }
        runCurrent()

        moveTo(Lifecycle.State.CREATED)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, refreshCount)

        moveTo(Lifecycle.State.STARTED)
        assertEquals(2, refreshCount)

        autoRefresh.cancel()
    }

    @Test
    fun `下拉就立刻更新`() = runTest(dispatcher) {
        viewModel.refresh()
        runCurrent()

        assertEquals(1, refreshCount)
        assertEquals(6, viewModel.state.value.departures.size) // 四條路線，713、715 另有再下一班
    }
}
