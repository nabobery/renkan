package app.renkan.source

import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
}
