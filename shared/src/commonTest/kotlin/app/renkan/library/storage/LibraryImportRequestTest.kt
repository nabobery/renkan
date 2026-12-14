package app.renkan.library.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LibraryImportRequestTest {

    private val chapter = LocalChapterImport("folder/chapter.cbz", "1", null, pagesNamed("1.png"))

    @Test
    fun blankOrMissingValuesAreRejected() {
        assertFailsWith<IllegalArgumentException> { LocalChapterImport(" ", "1", null, pagesNamed("1.png")) }
        assertFailsWith<IllegalArgumentException> { LocalChapterImport("a.cbz", "1", null, emptyList()) }
        assertFailsWith<IllegalArgumentException> { LocalPageImport("", 0) }
        assertFailsWith<IllegalArgumentException> { LocalPageImport("1.png", -1) }
        assertFailsWith<IllegalArgumentException> { LocalPageImport("1.png", 0, "A".repeat(64)) }
        assertFailsWith<IllegalArgumentException> { LocalPageImport("1.png", 0, "a".repeat(63)) }
        assertFailsWith<IllegalArgumentException> {
            LocalChapterImport("a.cbz", "1", null, listOf(LocalPageImport("1.png", 3), LocalPageImport("2.png", 3)))
        }
        assertFailsWith<IllegalArgumentException> { LocalEditionImport("", null, null, listOf(chapter)) }
        assertFailsWith<IllegalArgumentException> { LocalEditionImport("Title", null, "", listOf(chapter)) }
        assertFailsWith<IllegalArgumentException> { LocalEditionImport("Title", null, null, emptyList()) }
        assertFailsWith<IllegalArgumentException> { SourceReference("", "key") }
        assertFailsWith<IllegalArgumentException> { SourceReference("1", "\t") }
    }

    @Test
    fun eachAccessReferenceAppearsOnceInAnImport() {
        assertFailsWith<IllegalArgumentException> { LocalEditionImport("Title", null, null, listOf(chapter, chapter.copy(number = "2"))) }
        assertFailsWith<IllegalArgumentException> { LocalEditionImport("Title", null, chapter.fileReference, listOf(chapter)) }
    }

    @Test
    fun valuesThatOnlyLookAlikeAreAccepted() {
        val names = listOf("1.png", "1.png", "café.png", "café.png")
        val edition = LocalEditionImport(
            seriesTitle = " Title ",
            editionName = "",
            containerReference = "folder",
            chapters = listOf(chapter.copy(pages = names.asPages()), chapter.copy(fileReference = "Folder/chapter.cbz")),
            source = SourceReference("007", " 7"),
        )
        assertEquals(names, edition.chapters[0].pageNames)
    }
}
