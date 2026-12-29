package app.renkan.source

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SourceWireTest {
    private val titles = ListedTitles(listOf(ListedTitle("/series/1", "Renkan · 連環"), ListedTitle("/series/2", "", "https://library.example/2.jpg")), hasMore = true)

    private val abilities = SourceAbilities(
        latest = true,
        listOf(
            SourceFilter.Heading(""), SourceFilter.Select("Type", listOf("Series", "Books"), 1), SourceFilter.Text("Year", "2020"),
            SourceFilter.Sort("Order", listOf("Name", "Date"), SortOrder(1, ascending = false)), SourceFilter.Sort("Other", emptyList(), null),
            SourceFilter.Group("Genres", listOf(SourceFilter.Toggle("Drama", true), SourceFilter.Group("More", listOf(SourceFilter.Include("Comedy", IncludeRule.Exclude))))),
        ),
    )
    private val search = SourceQuery.Search(
        "連環",
        listOf(
            FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Books"))), FilterChoice(listOf(FilterStep("Year")), FilterValue.Text("1999")),
            FilterChoice(listOf(FilterStep("Genres"), FilterStep("Drama", 1, 2)), FilterValue.Toggle(false)),
            FilterChoice(listOf(FilterStep("Genres"), FilterStep("More"), FilterStep("Comedy")), FilterValue.Include(IncludeRule.Include)),
            FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Name"), ascending = true)),
        ),
    )

    @Test
    fun pageOrderIsFixedOnEachSideOfTheWire() {
        val pages = listOf(SourcePage(1, "/z", null), SourcePage(0, "/a", null), SourcePage(2, "/m", null))
        val encoded = byteArrayOf(
            0, 0, 0, 3,
            0, 0, 0, 1, 0, 0, 0, 2, 47, 122, 0,
            0, 0, 0, 0, 0, 0, 0, 2, 47, 97, 0,
            0, 0, 0, 2, 0, 0, 0, 2, 47, 109, 0,
        )
        assertContentEquals(encoded, SourceWire.write(pages))
        assertEquals(pages, SourceWire.pages(encoded))
    }

    @Test
    fun chapterOrderIsFixedOnEachSideOfTheWire() {
        val chapters = ListedChapters("", listOf(ListedChapter("z", ""), ListedChapter("a", "")))
        val encoded = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 2,
            0, 0, 0, 1, 122, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 1, 97, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        )
        assertContentEquals(encoded, SourceWire.write(chapters))
        assertEquals(chapters, SourceWire.chapters(encoded))
    }

    @Test
    fun anUnsupportedBodyIsDistinctFromOtherFailuresAndACompleteBody() {
        for (problem in listOf(SourceProblem.Unsupported, SourceProblem.Unavailable, SourceProblem.AddressRefused, SourceProblem.Failed)) {
            val bytes = sent { it.fail(SourceFailure(problem)) }
            val failure = assertFailsWith<SourceFailure>(problem.name) { FramedInput(bytes.inputStream()).readBytes() }
            assertEquals(problem, failure.problem)
        }
    }

    @Test
    fun anExtensionCannotClaimLocalPermissionsOrCancellation() {
        for (problem in listOf(SourceProblem.KeyStoreLocked, SourceProblem.KeyStoreDenied, SourceProblem.KeyStoreUnavailable, SourceProblem.PermissionDenied, SourceProblem.Cancelled, SourceProblem.HostUnsupported, SourceProblem.RuntimeUnsupported)) {
            val bytes = sent { it.fail(SourceFailure(problem)) }
            assertEquals(SourceProblem.Failed, assertFailsWith<SourceFailure>(problem.name) { FramedInput(bytes.inputStream()).readBytes() }.problem)
        }
    }

    @Test
    fun bodyEndsOnlyWhereItsWriterSaidSo() {
        val bytes = sent { out -> out.write(ByteArray(100_000) { it.toByte() }); out.finish() }
        assertContentEquals(ByteArray(100_000) { it.toByte() }, FramedInput(ByteArrayInputStream(bytes)).readBytes())
        for (cut in listOf(0, 1, 4, 5, bytes.size - 4, bytes.size - 1)) {
            assertFailsWith<IOException>("cut at $cut") { FramedInput(ByteArrayInputStream(bytes.copyOf(cut))).readBytes() }
        }
    }

    @Test
    fun failureAfterPartOfTheBodyReachesTheReader() {
        val bytes = sent { out -> out.write(byteArrayOf(1, 2)); out.fail(SourceFailure(SourceProblem.TimedOut)) }
        val input = FramedInput(ByteArrayInputStream(bytes))
        assertEquals(1, input.read())
        assertEquals(2, input.read())
        assertEquals(SourceProblem.TimedOut, assertFailsWith<SourceFailure> { input.read() }.problem)
    }

    @Test
    fun chunkWithAnImpossibleLengthIsRefused() {
        for (length in listOf(-2, Int.MIN_VALUE, FramedOutput.MAX_CHUNK + 1, Int.MAX_VALUE)) {
            val bytes = ByteArrayOutputStream().also { java.io.DataOutputStream(it).writeInt(length) }.toByteArray()
            assertFailsWith<IOException>("$length") { FramedInput(ByteArrayInputStream(bytes)).read() }
        }
    }

    @Test
    fun answersComeBackAsTheyWere() {
        assertEquals(titles, SourceWire.titles(SourceWire.write(titles)))
        val chapters = ListedChapters("Title", listOf(ListedChapter("/books/1", "Ch. 42 - A", 42f, listOf("A, B", "C")), ListedChapter("/books/2", "Ch. 42.5", null)))
        assertEquals(chapters, SourceWire.chapters(SourceWire.write(chapters)))
        val detailed = chapters.copy(details = TitleDetails("W", "A", "About\nit", listOf("Drama", "連環"), TitleStatus.OnHiatus, "https://c", "https://p"))
        assertEquals(detailed, SourceWire.chapters(SourceWire.write(detailed)))
        assertEquals(abilities, SourceWire.abilities(SourceWire.write(abilities)))
        assertEquals(search to 7, SourceWire.search(SourceWire.write(search, 7)))
        val pages = listOf(SourcePage(0, "", "http://127.0.0.1/1"), SourcePage(1, "/p", null))
        assertEquals(pages, SourceWire.pages(SourceWire.write(pages)))
    }

    @Test
    fun damagedAnswersAreRefusedWhole() {
        val whole = SourceWire.write(titles)
        for (cut in whole.indices) assertNull(SourceWire.titles(whole.copyOf(cut)), "cut at $cut")
        assertNull(SourceWire.titles(whole + 0))
        val tree = SourceWire.write(abilities)
        for (cut in tree.indices) assertNull(SourceWire.abilities(tree.copyOf(cut)), "cut at $cut")
        val asked = SourceWire.write(search, 1)
        for (cut in asked.indices) assertNull(SourceWire.search(asked.copyOf(cut)), "cut at $cut")
    }

    @Test
    fun answersBeyondTheLimitsAreRefused() {
        val long = "x".repeat(SourceWire.MAX_KEY + 1)
        assertNull(SourceWire.titles(SourceWire.write(ListedTitles(listOf(ListedTitle(long, "t")), false))))
        fun nested(depth: Int): SourceAbilities = SourceAbilities(false, (1..depth).fold(emptyList()) { inner, _ -> listOf(SourceFilter.Group("g", inner)) })
        assertEquals(nested(SourceWire.MAX_DEPTH - 1), SourceWire.abilities(SourceWire.write(nested(SourceWire.MAX_DEPTH - 1))))
        assertNull(SourceWire.abilities(SourceWire.write(nested(SourceWire.MAX_DEPTH))))
        val heading = SourceFilter.Heading("")
        assertNull(SourceWire.abilities(SourceWire.write(SourceAbilities(false, List(SourceWire.MAX_FILTERS + 1) { heading }))))
        assertNull(SourceWire.chapters(SourceWire.write(ListedChapters("", emptyList(), TitleDetails(description = "x".repeat(SourceWire.MAX_DESCRIPTION + 1))))))
        val page = SourcePage(0, "", "u")
        assertEquals(SourceWire.MAX_PAGES, SourceWire.pages(SourceWire.write(List(SourceWire.MAX_PAGES) { page }))?.size)
        assertNull(SourceWire.pages(SourceWire.write(List(SourceWire.MAX_PAGES + 1) { page })))
    }

    private fun sent(write: (FramedOutput) -> Unit) = ByteArrayOutputStream().also { write(FramedOutput(it)) }.toByteArray()

    @Test
    fun filtersAreCountedOverAllGroupsTogether() {
        fun abilities(groups: Int) = SourceAbilities(true, List(groups) { SourceFilter.Group("G$it", List(1_000) { SourceFilter.Toggle("T", false) }) })
        assertEquals(abilities(19), SourceWire.abilities(SourceWire.write(abilities(19))))
        assertNull(SourceWire.abilities(SourceWire.write(abilities(20))))
        val options = SourceAbilities(true, List(5) { SourceFilter.Select("S$it", List(4_500) { "O" }, 0) })
        assertNull(SourceWire.abilities(SourceWire.write(options)))
    }
}
