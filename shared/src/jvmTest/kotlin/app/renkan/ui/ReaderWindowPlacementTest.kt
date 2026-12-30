package app.renkan.ui

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.WindowBounds
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReaderWindowPlacementTest {
    private val main = WindowBounds(0, 25, 1440, 875)
    private val left = WindowBounds(-1920, 0, 1920, 1040)

    @Test
    fun boundsOnAScreenStayAsTheyAre() {
        assertEquals(WindowBounds(100, 100, 720, 700), WindowBounds(100, 100, 720, 700).fittedTo(listOf(main, left)))
        assertEquals(WindowBounds(-1800, 40, 720, 900), WindowBounds(-1800, 40, 720, 900).fittedTo(listOf(main, left)))
    }

    @Test
    fun boundsOnAScreenNoLongerConnectedMoveOntoTheFirstScreen() {
        assertEquals(WindowBounds(0, 25, 720, 875), WindowBounds(-1800, 40, 720, 900).fittedTo(listOf(main)))
        assertEquals(WindowBounds(720, 200, 720, 700), WindowBounds(5000, 3000, 720, 700).fittedTo(listOf(main)))
    }

    @Test
    fun boundsAcrossAScreenEdgeMoveWhollyOntoTheScreenHoldingMostOfThem() {
        assertEquals(WindowBounds(720, 100, 720, 700), WindowBounds(1000, 100, 720, 700).fittedTo(listOf(main, left)))
        assertEquals(WindowBounds(-720, 100, 720, 700), WindowBounds(-500, 100, 720, 700).fittedTo(listOf(main, left)))
        assertEquals(WindowBounds(0, 25, 720, 700), WindowBounds(-100, -300, 720, 700).fittedTo(listOf(main)))
    }

    @Test
    fun boundsAtTheEdgesOfTheCoordinatesMoveOntoTheFirstScreen() {
        val one = WindowBounds(0, 0, 1920, 1080)
        val two = WindowBounds(1920, 0, 1920, 1080)
        assertEquals(WindowBounds(0, 10, 720, 900), WindowBounds(Int.MIN_VALUE, 10, 720, 900).fittedTo(listOf(one, two)))
        assertEquals(WindowBounds(1200, 10, 720, 900), WindowBounds(Int.MAX_VALUE - 100, 10, 720, 900).fittedTo(listOf(one, two)))
    }

    @Test
    fun boundsLargerThanTheScreenShrinkToIt() {
        assertEquals(main, WindowBounds(-50, 0, 3000, 2000).fittedTo(listOf(main)))
    }

    @Test
    fun withoutAScreenNothingIsFitted() {
        assertNull(WindowBounds(0, 0, 720, 900).fittedTo(emptyList()))
    }

    @Test
    fun theLastPlacedReaderWindowIsWhereTheNextOneOpensAfterReopening() = libraryTest { path ->
        withLibrary(path) { db ->
            val placement = ReaderWindowPlacement { db }
            placement.load()
            assertEquals(ReaderWindowOpening(WindowPosition.PlatformDefault, DpSize(720.dp, 900.dp)), placement.opening(listOf(main), othersOpen = false))
            placement.placed(WindowBounds(200, 60, 640, 800))
            placement.placed(WindowBounds(-1800, 40, 700, 960))
            assertEquals(WindowBounds(-1800, 40, 700, 960), db.read { it.settings[DeviceSetting.ReaderWindowBounds] })
        }
        withLibrary(path) { db ->
            val placement = ReaderWindowPlacement { db }
            placement.load()
            assertEquals(
                ReaderWindowOpening(WindowPosition((-1800).dp, 40.dp), DpSize(700.dp, 960.dp)),
                placement.opening(listOf(main, left), othersOpen = false),
            )
            // The screen it was on is gone, so it opens wholly on the one that is left.
            assertEquals(ReaderWindowOpening(WindowPosition(0.dp, 25.dp), DpSize(700.dp, 875.dp)), placement.opening(listOf(main), othersOpen = false))
            // Beside an open reader window it keeps the size, and the system places it so it does not cover that window.
            assertEquals(ReaderWindowOpening(WindowPosition.PlatformDefault, DpSize(700.dp, 875.dp)), placement.opening(listOf(main), othersOpen = true))
        }
    }
}
