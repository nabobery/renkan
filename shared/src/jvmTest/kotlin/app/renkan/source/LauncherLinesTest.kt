package app.renkan.source

import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LauncherLinesTest {
    @Test
    fun theSuspendedHelperIsTakenOnlyFromTheLineThatNamesItsIdAndStart() {
        val written = PipedOutputStream()
        val lines = LauncherLines(PipedInputStream(written))
        written.write("job flags=1\nhelper session=renkan.test.0123\nhelper suspended pid=4242\n".encodeToByteArray())
        written.flush()
        // A line without the start time names no helper Renkan could check.
        assertFailsWith<java.util.concurrent.TimeoutException> { lines.suspended.get(200, TimeUnit.MILLISECONDS) }
        written.write("helper suspended pid=4242 created=133456789012345678\n".encodeToByteArray())
        written.flush()
        assertEquals(4242 to 133456789012345678L, lines.suspended.get(5, TimeUnit.SECONDS))
        written.close()
    }

    @Test
    fun aLauncherThatEndsBeforeNamingAHelperFailsTheStartWithWhatItSaid() {
        val lines = LauncherLines(ByteArrayInputStream("refused: protect AC 5\n".encodeToByteArray()))
        val failure = assertFailsWith<ExecutionException> { lines.suspended.get(5, TimeUnit.SECONDS) }
        assertTrue("refused: protect AC 5" in failure.cause?.message.orEmpty(), failure.cause?.message)
    }

    @Test
    fun theVerdictIsReadOnlyOnceEverythingTheLauncherWroteWasRead() {
        val written = PipedOutputStream()
        val lines = LauncherLines(PipedInputStream(written))
        written.write("helper scans=3\nhelper verdict=pass\n".encodeToByteArray())
        written.flush()
        // The launcher may still write, so nothing is judged yet.
        assertNull(lines.verdict(200.milliseconds))
        written.write("helper profile removed\n".encodeToByteArray())
        written.close()
        assertEquals("pass", lines.verdict(5.seconds))
    }

    @Test
    fun aVerdictOutlastsAnyNumberOfOtherLines() {
        val text = "helper scan\n".repeat(10_000) + "helper verdict=fail storage write\n"
        assertEquals("fail storage write", LauncherLines(ByteArrayInputStream(text.encodeToByteArray())).verdict(5.seconds))
    }

    @Test
    fun noVerdictOrMoreThanOneOrAStreamThatBrokeGivesNone() {
        assertNull(LauncherLines(ByteArrayInputStream("helper scans=1\n".encodeToByteArray())).verdict(5.seconds))
        assertNull(LauncherLines(ByteArrayInputStream("helper verdict=fail x\nhelper verdict=pass\n".encodeToByteArray())).verdict(5.seconds))
        val broken = object : InputStream() {
            private val head = ByteArrayInputStream("helper verdict=pass\n".encodeToByteArray())
            override fun read(): Int = head.read().takeIf { it != -1 } ?: throw IOException("The pipe broke.")
        }
        assertNull(LauncherLines(broken).verdict(5.seconds))
    }
}
