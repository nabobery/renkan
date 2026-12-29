package app.renkan.library

import app.renkan.library.storage.CategoryId
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.ImportedOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class LibraryFilterTest {

    private val reading = LibraryCategory(CategoryId("reading"), "Fixture Reading", hidden = false)
    private val hidden = LibraryCategory(CategoryId("hidden"), "Fixture Hidden", hidden = true)

    private fun edition(id: String, favorite: Boolean = false, vararg categories: LibraryCategory) =
        LibraryEdition(EditionId(id), id, null, emptyList(), favorite = favorite, categories = categories.mapTo(HashSet()) { it.id })

    private val standard = edition("standard", favorite = true, reading)
    private val collector = edition("collector", favorite = true, hidden)
    private val both = edition("both", favorite = false, reading, hidden)
    private val plain = edition("plain")

    private fun entry(edition: LibraryEdition) =
        LibraryHistoryEntry(ChapterId("${edition.id.value}-1"), edition.id, "Ch. 1", edition.seriesTitle, null, Instant.fromEpochMilliseconds(0))

    private val state = LibraryState(
        loaded = true,
        editions = listOf(standard, collector, both, plain),
        categories = listOf(reading, hidden),
        history = listOf(entry(collector), entry(standard), entry(both)),
    )

    @Test
    fun historyNeedsSourceAccessOnlyForAListedChapterWithoutLocalPages() {
        val file = entry(standard)
        val listed = file.copy(unlisted = false)
        for (readsSources in listOf(true, false)) {
            assertEquals(true, file.canOpen(readsSources))
            assertEquals(readsSources, listed.canOpen(readsSources))
            assertEquals(false, listed.copy(unlisted = true).canOpen(readsSources))
            assertEquals(false, file.copy(disconnected = true).canOpen(readsSources))
            assertEquals(true, listed.copy(downloaded = true).canOpen(readsSources))
            assertEquals(true, listed.copy(unlisted = true, downloaded = true).canOpen(readsSources))
        }
    }

    @Test
    fun editionsOfHiddenCategoriesAreListedOnlyWhenTheirCategoryIsChosen() {
        assertEquals(listOf(standard, plain), state.editionsFor(LibraryFilter.All))
        assertEquals(listOf(standard), state.editionsFor(LibraryFilter.Favorites))
        assertEquals(listOf(standard, both), state.editionsFor(LibraryFilter.Category(reading.id)))
        assertEquals(listOf(collector, both), state.editionsFor(LibraryFilter.Category(hidden.id)))
        assertEquals(emptyList(), state.editionsFor(LibraryFilter.Category(CategoryId("deleted"))))
    }

    @Test
    fun openCategoryShowsMixedLocalAndSourceTitlesButNoMixedImports() {
        val remote = both.copy(id = EditionId("remote"), sourceName = "Source")
        val imported = both.copy(id = EditionId("imported"), importedFrom = ImportedOrigin("0", null))
        val mixed = state.copy(editions = listOf(both, remote, imported))
        assertEquals(listOf(both, remote), mixed.editionsFor(LibraryFilter.Category(reading.id)))
        assertEquals(mixed.editions, mixed.editionsFor(LibraryFilter.Category(hidden.id)))
    }

    @Test
    fun showingACategoryAgainListsItsEditionsEverywhere() {
        val shown = state.copy(categories = listOf(reading, hidden.copy(hidden = false)))

        assertEquals(listOf(standard, collector, both, plain), shown.editionsFor(LibraryFilter.All))
        assertEquals(shown.history, shown.historyFor(includeHidden = false))
    }

    @Test
    fun historyLeavesOutEditionsOfHiddenCategoriesUnlessAskedFor() {
        assertEquals(listOf(entry(standard)), state.historyFor(includeHidden = false))
        assertEquals(state.history, state.historyFor(includeHidden = true))
    }

    @Test
    fun historyShowsUpToItsLengthWithAndWithoutHiddenCategories() {
        val hiddenReads = (1..LibraryState.HISTORY_LENGTH).map { entry(collector).copy(chapterId = ChapterId("collector-$it")) }
        val long = state.copy(history = hiddenReads + entry(standard))

        assertEquals(listOf(entry(standard)), long.historyFor(includeHidden = false))
        assertEquals(hiddenReads, long.historyFor(includeHidden = true))
    }
}
