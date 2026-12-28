package app.renkan.library

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class DesktopLibraryShutdownTest {
    @Test
    fun failuresAreReportedAndEveryRemainingStepRunsBeforeExit() = runBlocking {
        val events = mutableListOf<String>()
        quitDesktopLibrary(
            { throw IOException("settings") },
            { events += "downloads" },
            { throw IllegalStateException("schedule") },
            { events += "library" },
            { events += "offline" },
            report = { events += "failed ${it.message}" },
            exit = { events += "exit" },
        )
        assertEquals(listOf("failed settings", "downloads", "failed schedule", "library", "offline", "exit"), events)
    }

    @Test
    fun cancellationIsRethrownAfterClosingTheStoresAndExiting() = runBlocking {
        val events = mutableListOf<String>()
        val cancellation = CancellationException("cancelled")
        val thrown = assertFailsWith<CancellationException> {
            quitDesktopLibrary(
                { throw cancellation },
                { events += "library" },
                { events += "offline" },
                report = { events += "reported" },
                exit = { events += "exit" },
            )
        }
        assertSame(cancellation, thrown)
        assertEquals(listOf("library", "offline", "exit"), events)
    }
}
