package app.renkan.activation

import app.renkan.catalog.SourceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TrialAnswerTest {

    private val report = TrialReport(
        TrialOutcome.Started(listOf(ProvidedSource(SourceId(Long.MIN_VALUE), "One", "en"), ProvidedSource(SourceId(Long.MAX_VALUE), "Ünë 漫画", ""))),
        listOf(RuntimeModule("images", 3, 2)),
        listOf(ModuleLookup("images", ModuleAnswer.Accepted), ModuleLookup("sound", ModuleAnswer.TooOld)),
    )

    private fun crossed(report: TrialReport) = TrialAnswer.decode(TrialAnswer.encode(report))
    private fun crossed(source: ProvidedSource) = crossed(TrialReport(TrialOutcome.Started(listOf(source))))

    @Test
    fun adjacentIdsAboveTheSafeIntegerLimitKeepEveryDigit() {
        val ids = listOf("9007199254740993", "9007199254740992", "4508733312114627536")
        val sources = ids.map { ProvidedSource(assertNotNull(SourceId.parse(it)), "Komga", "all") }
        val answer = assertNotNull(crossed(TrialReport(TrialOutcome.Started(sources))))
        assertEquals(ids, (answer.outcome as TrialOutcome.Started).sources.map { it.id.toString() })
    }

    @Test
    fun aReportArrivesAsItWasSent() {
        for (outcome in listOf(report.outcome, TrialOutcome.Incompatible("a.B"), TrialOutcome.Failed("no"))) {
            assertEquals(report.copy(outcome = outcome), crossed(report.copy(outcome = outcome)))
        }
    }

    @Test
    fun aReportThatIsCutShortOrGoesOnIsRefused() {
        val bytes = TrialAnswer.encode(report)
        for (length in bytes.indices) assertNull(TrialAnswer.decode(bytes.copyOf(length)), "$length of ${bytes.size} bytes")
        assertNull(TrialAnswer.decode(bytes + 0))
    }

    @Test
    fun aLanguageIsNeverMistakenForAnother() {
        val longest = ProvidedSource(SourceId(1), "One", "e".repeat(100))
        assertEquals(longest, (assertNotNull(crossed(longest)).outcome as TrialOutcome.Started).sources.single())
        assertNull(crossed(longest.copy(language = "e".repeat(101))))
        assertNull(crossed(longest.copy(language = "e\nn")))
    }

    @Test
    fun textThatIsOnlyShownIsMadeFitToShow() {
        val source = (assertNotNull(crossed(ProvidedSource(SourceId(1), "a\nb" + "c".repeat(200), "en"))).outcome as TrialOutcome.Started).sources.single()
        assertEquals("a b" + "c".repeat(97), source.name)
        assertEquals(TrialOutcome.Failed("a b"), crossed(TrialReport(TrialOutcome.Failed("a\u0000b")))?.outcome)
    }

    @Test
    fun whatNoTrialCanReportIsRefused() {
        assertNull(crossed(report.copy(outcome = TrialOutcome.Started(List(1_001) { ProvidedSource(SourceId(it.toLong()), "", "en") }))))
        assertNull(crossed(report.copy(modules = listOf(RuntimeModule("images", 0, 0)))))
        assertNull(crossed(report.copy(modules = List(101) { RuntimeModule("images", 1, 1) })))
        val answer = TrialAnswer.encode(report).also { it[it.size - 1] = 99 }
        assertNull(TrialAnswer.decode(answer))
    }
}
