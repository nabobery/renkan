package app.renkan.source

import eu.kanade.tachiyomi.source.model.SChapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SourceChaptersTest {
    private fun chapter(change: SChapter.() -> Unit = {}) = SChapter.create().apply { url = "/c"; name = "One"; change() }

    @Test
    fun groupsAreReadFromTheListOrTheOlderText() {
        assertEquals(listOf("A, B", "C"), chapter { scanlators = listOf("A, B", " ", "C"); scanlator = "ignored" }.toListed().groups)
        assertEquals(listOf("A, B"), chapter { scanlator = "A, B" }.toListed().groups)
        assertEquals(emptyList(), chapter { scanlator = " " }.toListed().groups)
    }

    @Test
    fun sourceGetsTheChapterBackAsItListedIt() {
        for (listed in listOf(ListedChapter("/c", "One", 2.5f, listOf("A, B", "C")), ListedChapter("/c", "One"))) {
            assertEquals(listed, listed.toSource().toListed())
        }
        val back = ListedChapter("/c", "One", 0f, listOf("A", "B")).toSource()
        assertEquals("A, B" to listOf("A", "B"), back.scanlator to back.scanlators)
        val bare = ListedChapter("/c", "One").toSource()
        assertEquals(-1f, bare.chapter_number)
        assertNull(bare.scanlator)
    }
}
