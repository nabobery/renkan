package app.renkan.library.refresh

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What a start of the job tells of itself names nothing a source or the library said. */
class RefreshJobReportTest {
    @Test
    fun aFailureIsToldByItsKindAlone() {
        val failure = IOException("Sentinel Title at https://sentinel.example/series/1")

        val report = refreshJobReport(starts = 1, lastEnd = refreshJobEnd(Result.failure(failure)), lastSync = RefreshJobSync.Failed)

        assertFalse("Sentinel" in report, report)
        assertFalse("sentinel.example" in report, report)
        assertEquals("job starts: 1; last end: RunFailed; last sync: Failed", report)
    }

    @Test
    fun anEndSaysWhetherItAskedToRunAgain() {
        assertEquals(RefreshJobEnd.RunAgain, refreshJobEnd(Result.success(true)))
        assertEquals(RefreshJobEnd.Done, refreshJobEnd(Result.success(false)))
        assertEquals("job starts: 0; last end: none; last sync: none", refreshJobReport(starts = 0, lastEnd = null, lastSync = null))
    }
}
