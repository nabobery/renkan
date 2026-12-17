package app.renkan.backup

import app.renkan.backup.BlockReason.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A record is free to show or use only when the file proves that nothing hid it. */
class AidokuLockTest {

    private val composed = "caf\u00E9"
    private val decomposed = "cafe\u0301"
    private val shelved = listOf("open", "private", "both", "loose")

    /** In reading history, but not in the library. */
    private val titles = shelved + "outside"
    private val perTitle = listOf(BackupGroup.Manga, BackupGroup.Chapters, BackupGroup.History, BackupGroup.Trackers)
    private val nobody = emptySet<BlockReason>()

    private fun library(settings: Map<String, Any>?, vararg more: Pair<String, Any>) = backup(
        "library" to listOf(libraryRow("open", listOf("Open")), libraryRow("private", listOf("Private")), libraryRow("both", listOf("Open", "Private")), libraryRow("loose")).map { it + ("lastRead" to someDate) },
        "manga" to titles.map { mangaRow(it) },
        "chapters" to titles.map { chapterRow("c", it) },
        "history" to titles.map { historyRow("c", it) },
        "trackItems" to titles.map { trackerRow("t", it) },
        "categories" to listOf("Open", "Private"),
        *more,
        settings = settings,
    )

    private suspend fun decoded(settings: Map<String, Any>?, vararg more: Pair<String, Any>) = aidoku(library(settings, *more))

    /** Every group of rows with one per title agrees, so no dependent is easier to see than its title. */
    private fun withheld(result: BackupDecoding.AidokuDecoded): Map<String, Set<BlockReason>> {
        val manga = result.excluded(BackupGroup.Manga)
        perTitle.forEach { assertEquals(manga, result.excluded(it), "$it") }
        assertEquals(manga.take(shelved.size), result.excluded(BackupGroup.Library))
        return titles.zip(manga).toMap().filterValues { it.isNotEmpty() }
    }

    @Test
    fun anUnlockedLibraryIsFreeWhateverIsListed() = decoding {
        listOf(locks(), locks(library = 0, history = 0), locks(categories = null), locks(categories = 7)).forEach { settings ->
            val result = decoded(settings)
            assertEquals(emptyMap(), withheld(result), "$settings")
            assertEquals(listOf(0, 1), result.eligible(BackupGroup.Categories))
            assertNotNull(result.visibleMembership(0)!!.readAt)
        }
    }

    @Test
    fun aLockedLibraryKeepsOnlyTitlesInOpenCategories() = decoding {
        for (on in listOf<Any>(true, 1)) {
            val result = decoded(locks(library = on))
            assertEquals(listOf("private", "both", "loose", "outside").associateWith { setOf(LibraryLocked) }, withheld(result))
            assertEquals(listOf(nobody, setOf(LibraryLocked)), result.excluded(BackupGroup.Categories))
        }
        assertEquals(setOf("loose", "outside"), withheld(decoded(locks(library = true, categories = emptyList<String>()))).keys)
    }

    @Test
    fun anEmptyLockedCategoryIsHiddenToo() = decoding {
        val result = decoded(locks(library = true, categories = listOf("Private", "Empty")), "categories" to listOf("Empty", "Open", "Private"))
        assertEquals(listOf(1), result.eligible(BackupGroup.Categories))
        assertEquals(nobody, result.excluded(BackupGroup.Manga)[0])
    }

    @Test
    fun anUnknownLibraryLockWithholdsEveryTitleAndCategory() = decoding {
        val unknown = listOf(null, 2, -1, "false", "", 0.0, 1.0, listOf("x")).map { locks(library = it) } + locks(library = true, categories = null) + locks(library = true, categories = "Private")
        unknown.forEach { settings ->
            val result = decoded(settings)
            assertEquals(titles.associateWith { setOf(LibraryLockUnknown) }, withheld(result), "$settings")
            assertEquals(List(2) { setOf(LibraryLockUnknown) }, result.excluded(BackupGroup.Categories), "$settings")
        }
    }

    @Test
    fun missingSettingsLeaveBothLocksUnknown() = decoding {
        listOf(plist(library(null)), json(library(null)).encodeToByteArray()).forEach { bytes ->
            val result = aidoku(bytes)
            assertEquals(List(4) { setOf(LibraryLockUnknown) }, result.excluded(BackupGroup.Library))
            assertEquals(List(4) { setOf(LibraryLockUnknown) } + setOf(setOf(LibraryLockUnknown, HistoryLockUnknown)), result.excluded(BackupGroup.Manga))
            assertEquals(List(5) { setOf(LibraryLockUnknown, HistoryLockUnknown) }, result.excluded(BackupGroup.History))
            assertTrue(shelved.indices.all { result.visibleMembership(it) == null })
        }
    }

    @Test
    fun aLockNamingASavedFilterOrNothingInTheFileWithholdsEveryTitle() = decoding {
        val filtered = "categories" to listOf("Open", "Private", filterRow("Saved"), filterRow("Shared"), "Shared")
        val cases = listOf("Elsewhere", "Saved", "Shared").map { decoded(locks(library = true, categories = listOf(it)), filtered) } +
            decoded(locks(library = true, categories = listOf("Private", "Elsewhere"))) +
            decoded(locks(library = true), "categories" to emptyList<String>())
        cases.forEach { assertEquals(titles.toSet(), withheld(it).keys) }
        cases.forEach { assertTrue(UnmatchedLock in it.excluded(BackupGroup.Manga)[0]) }
        // The plain category that shares the filter's name is the locked one.
        assertTrue(4 !in cases[2].eligible(BackupGroup.Categories))
    }

    @Test
    fun aLockedLibraryWithoutCategoryListsWithholdsItsTitles() = decoding {
        val rows = "library" to shelved.map { libraryRow(it, categories = null) }
        assertEquals(titles.toSet(), withheld(decoded(locks(library = true, categories = emptyList<String>()), rows)).keys)
        assertEquals(emptyMap(), withheld(decoded(locks(), rows)))
    }

    @Test
    fun aHistoryLockAlsoHidesReadingDatesAndTitlesKnownOnlyFromHistory() = decoding {
        mapOf<Any?, BlockReason>(true to HistoryLocked, 1 to HistoryLocked, null to HistoryLockUnknown, 2 to HistoryLockUnknown, "0" to HistoryLockUnknown).forEach { (value, reason) ->
            val result = decoded(locks(history = value))
            val outsideOnly = List(shelved.size) { nobody } + setOf(setOf(reason))
            listOf(BackupGroup.Manga, BackupGroup.Chapters, BackupGroup.Trackers).forEach { assertEquals(outsideOnly, result.excluded(it), "$it, lock $value") }
            assertEquals(List(titles.size) { setOf(reason) }, result.excluded(BackupGroup.History))
            assertEquals(setOf(reason), result.report.readingDates)

            val row = result.visibleMembership(0)!!
            assertNull(row.openedAt)
            assertNull(row.readAt)
            assertEquals(someDate.seconds, row.updatedAt.seconds)
            assertEquals(someDate.seconds, row.addedAt.seconds)
            // The snapshot still holds what the file says.
            assertEquals(someDate.seconds, result.snapshot.library!![0].openedAt!!.seconds)
        }
    }

    /** Answering an unknown lock may lift only that reason. */
    @Test
    fun everyReasonIsKeptBesideTheOthers() = decoding {
        val result = decoded(
            locks(library = null, history = true),
            "library" to listOf(libraryRow("open", listOf("Gone")), libraryRow("private"), libraryRow("both"), libraryRow("loose")),
            "chapters" to listOf(chapterRow("c", "open"), chapterRow("c", "private"), chapterRow("c", "private")),
        )
        assertEquals(setOf(LibraryLockUnknown, MissingCategory), result.excluded(BackupGroup.Manga)[0])
        assertEquals(setOf(LibraryLockUnknown, SameChapterKey), result.excluded(BackupGroup.Chapters)[1])
        assertEquals(setOf(LibraryLockUnknown, HistoryLocked, MissingCategory), result.excluded(BackupGroup.History)[0])
        assertEquals(setOf(LibraryLockUnknown, HistoryLocked, AmbiguousChapter), result.excluded(BackupGroup.History)[1])
    }

    /** Either lock alone withholds a row that both cover, so answering for one never shows what the other hides. */
    @Test
    fun aRowBehindBothLocksKeepsBothReasons() = decoding {
        for ((library, libraryReason) in listOf(locks(library = true) to LibraryLocked, locks(library = null) to LibraryLockUnknown)) {
            for ((history, historyReason) in listOf(true to HistoryLocked, null to HistoryLockUnknown)) {
                val result = decoded(library - "History.lockHistoryTab" + locks(null, null, history))
                val both = setOf(libraryReason, historyReason)
                for (group in listOf(BackupGroup.Manga, BackupGroup.Chapters, BackupGroup.Trackers)) {
                    assertEquals(setOf(libraryReason), result.excluded(group)[1], "$group")
                    assertEquals(both, result.excluded(group)[4], "$group")
                }
                assertEquals(List(4) { both }, result.excluded(BackupGroup.History).drop(1))
                assertEquals(historyReason in result.excluded(BackupGroup.History)[0], true)
                assertNull(result.visibleMembership(1))
                assertEquals(setOf(historyReason), result.report.readingDates)
            }
        }
    }

    @Test
    fun onlyGroupsOfRowsHaveEligibleRows() = decoding {
        val result = decoded(locks())
        val groups = perTitle + BackupGroup.Library + BackupGroup.Categories
        groups.forEach { assertEquals(nobody, result.report.excluded(it, 0), "$it") }
        (BackupGroup.entries - groups.toSet()).forEach { group ->
            assertFailsWith<IllegalArgumentException>("$group") { result.report.excluded(group, 0) }
        }
        for (position in listOf(-1, 5)) assertFailsWith<IllegalArgumentException> { result.report.excluded(BackupGroup.Manga, position) }
    }

    @Test
    fun aLockCoversBothSpellingsOfItsCategory() = decoding {
        for (names in listOf(listOf(composed, decomposed), listOf(decomposed, composed), listOf(composed), listOf(decomposed))) {
            for (locked in listOf(composed, decomposed)) {
                val result = aidoku(
                    backup(
                        "categories" to names + "Open",
                        "library" to names.mapIndexed { index, name -> libraryRow("book$index", listOf(name)) } + libraryRow("free", listOf("Open")),
                        settings = locks(library = true, categories = listOf(locked)),
                    ),
                )
                val expected = names.map { setOf(LibraryLocked) } + setOf(nobody)
                assertEquals(expected, result.excluded(BackupGroup.Categories), "$names, $locked locked")
                assertEquals(expected, result.excluded(BackupGroup.Library), "$names, $locked locked")
                assertEquals(names + "Open", result.snapshot.categories!!.map { it.title })
            }
        }
    }

    @Test
    fun aFilterMatchesALockInEitherSpelling() = decoding {
        val result = decoded(locks(library = true, categories = listOf(decomposed)), "categories" to listOf("Open", "Private", composed, filterRow(composed)))
        assertEquals(titles.toSet(), withheld(result).keys)
    }

    @Test
    fun lockNamesKeepCaseAndCompatibilityForms() = decoding {
        for (locked in listOf("open", "\uFF2Fpen", "Open ")) {
            val result = decoded(locks(library = true, categories = listOf(locked)), "categories" to listOf("Open", "Private", locked))
            assertEquals(nobody, result.excluded(BackupGroup.Manga)[0], locked)
            assertEquals(listOf(0, 1), result.eligible(BackupGroup.Categories), locked)
        }
    }

    /** Otherwise the second spelling would show what the first one hides. */
    @Test
    fun aProtectedTitleCoversItsOtherSpelling() = decoding {
        val pairs = listOf(
            (composed to SOURCE) to (decomposed to SOURCE),
            ("book" to "s$composed") to ("book" to "s$decomposed"),
        )
        for ((one, other) in pairs) for (keys in listOf(listOf(one, other), listOf(other, one))) {
            val result = aidoku(
                backup(
                    "categories" to listOf("Open", "Private"),
                    "library" to listOf(
                        libraryRow(keys[0].first, listOf("Private"), keys[0].second),
                        libraryRow(keys[1].first, listOf("Open"), keys[1].second),
                        libraryRow("free", listOf("Open")),
                    ),
                    "chapters" to keys.map { (key, source) -> chapterRow("c", key, source) } + chapterRow("c", "free"),
                    "history" to keys.map { (key, source) -> historyRow("c", key, source) } + historyRow("c", "free"),
                    settings = locks(library = true),
                ),
            )
            assertEquals(keys.map { (key, source) -> scoped(key, source) } + scoped("free"), result.snapshot.library!!.map { it.series })
            for (group in listOf(BackupGroup.Library, BackupGroup.Chapters, BackupGroup.History)) {
                assertEquals(listOf(setOf(LibraryLocked), setOf(LibraryLocked), nobody), result.excluded(group), "$group")
            }
        }
    }

    @Test
    fun aHistoryLockCoversTheOtherSpellingOfATitleItHides() = decoding {
        val pairs = listOf((composed to SOURCE) to (decomposed to SOURCE), ("book" to "s$composed") to ("book" to "s$decomposed"))
        for ((value, reason) in listOf(true to HistoryLocked, null to HistoryLockUnknown)) for ((one, other) in pairs) for ((shelf, read) in listOf(one to other, other to one)) {
            val keys = listOf(shelf, read, "free" to SOURCE)
            val result = aidoku(
                backup(
                    "library" to listOf(libraryRow(shelf.first, source = shelf.second), libraryRow("free")),
                    "manga" to keys.map { (key, source) -> mangaRow(key, source) },
                    "chapters" to keys.map { (key, source) -> chapterRow("c", key, source) },
                    settings = locks(history = value),
                ),
            )
            val expected = listOf(setOf(reason), setOf(reason), nobody)
            assertEquals(expected, result.excluded(BackupGroup.Manga))
            assertEquals(expected, result.excluded(BackupGroup.Chapters))
            assertEquals(listOf(setOf(reason), nobody), result.excluded(BackupGroup.Library))
        }
    }

    /** A category the file does not hold is not proved to be open, whichever spelling of the title names it. */
    @Test
    fun underALockAMissingCategoryCoversTheOtherSpellingToo() = decoding {
        for ((one, other) in listOf(composed to decomposed, decomposed to composed)) for (categories in listOf(listOf("Gone"), listOf("Open", "Gone"))) {
            val rows = arrayOf<Pair<String, Any>>(
                "categories" to listOf("Open", "Private"),
                "library" to listOf(libraryRow(one, categories), libraryRow(other, listOf("Open")), libraryRow("free", listOf("Open"))),
            )
            val result = aidoku(backup(*rows, settings = locks(library = true)))
            assertEquals(listOf(setOf(MissingCategory, LibraryLocked), setOf(LibraryLocked), nobody), result.excluded(BackupGroup.Library))
            assertNull(result.visibleMembership(1))
            assertEquals(listOf(setOf(MissingCategory), nobody, nobody), aidoku(backup(*rows)).excluded(BackupGroup.Library))
        }
    }

    /** Unicode 16 added this mark. A platform with older tables does not see that these two are one text. */
    private val newMark = listOf("x\u0315\u0897", "x\u0897\u0315")

    @Test
    fun aLockCoversCategoriesThePlatformCannotCompare() = decoding {
        for ((shelved, locked) in listOf(newMark, newMark.reversed())) {
            val groups = arrayOf<Pair<String, Any>>("categories" to newMark + "Open", "library" to listOf(libraryRow("book", listOf(shelved)), libraryRow("free", listOf("Open"))))
            val result = aidoku(backup(*groups, settings = locks(library = true, categories = listOf(locked))))
            assertEquals(listOf(setOf(LibraryLocked), setOf(LibraryLocked), nobody), result.excluded(BackupGroup.Categories))
            assertEquals(listOf(setOf(LibraryLocked), nobody), result.excluded(BackupGroup.Library))
            assertEquals(listOf(nobody, nobody), aidoku(backup(*groups)).excluded(BackupGroup.Library))
        }
    }

    /** These marks are old enough for every platform, so they hide nothing but the other spelling of what is locked. */
    @Test
    fun aLockCoversTheOtherSpellingBesideASupplementaryMark() = decoding {
        val selector = "\uDB40\uDD00"
        for ((one, other) in listOf(composed + selector to decomposed + selector, decomposed + selector to composed + selector)) {
            val result = aidoku(
                backup(
                    "categories" to listOf(one, other, "Open$selector"),
                    "library" to listOf(libraryRow("book", listOf(one)), libraryRow("free$selector", listOf("Open$selector"))),
                    settings = locks(library = true, categories = listOf(other)),
                ),
            )
            assertEquals(listOf(setOf(LibraryLocked), setOf(LibraryLocked), nobody), result.excluded(BackupGroup.Categories))
            assertEquals(listOf(setOf(LibraryLocked), nobody), result.excluded(BackupGroup.Library))
        }
    }

    @Test
    fun aLockCoversTitlesThePlatformCannotCompare() = decoding {
        for ((one, other) in listOf(newMark, newMark.reversed())) {
            val manga = "manga" to listOf(mangaRow(one), mangaRow(other), mangaRow("free"))
            val historyOnly = aidoku(backup(manga, "library" to listOf(libraryRow(one), libraryRow("free")), settings = locks(history = true)))
            assertEquals(listOf(setOf(HistoryLocked), setOf(HistoryLocked), nobody), historyOnly.excluded(BackupGroup.Manga))
            val rows = listOf(libraryRow(one, listOf("Open")), libraryRow(other, listOf("Private")), libraryRow("free", listOf("Open")))
            val private = aidoku(backup(manga, "categories" to listOf("Open", "Private"), "library" to rows, settings = locks(library = true)))
            assertEquals(listOf(setOf(LibraryLocked), setOf(LibraryLocked), nobody), private.excluded(BackupGroup.Manga))
        }
    }

    @Test
    fun aLockThatIsAnotherIntegerIsUnknownEvenOutsideTheRangeOfLong() = decoding {
        val root = backup("manga" to listOf(mangaRow("book")), settings = locks(library = 77))
        for (number in listOf("2", "9223372036854775808", "-9223372036854775809", "1" + "0".repeat(60))) {
            assertEquals(AidokuLock.Unknown, aidoku(json(root).replace(":77,", ":$number,").encodeToByteArray()).snapshot.locks.library, number)
        }
        val wide = listOf(byteArrayOf(0x14) + ByteArray(8) + byteArrayOf(-128) + ByteArray(7), byteArrayOf(0x14) + ByteArray(16) { -1 }.also { it[0] = 1 })
        for (integer in wide) {
            val objects = listOf(container(0xD0, 3, listOf(1, 3, 5, 2, 4, 6)), scalar("date"), scalar(someDate), scalar("manga"), container(0xA0, 0, emptyList()), scalar("settings")) +
                listOf(container(0xD0, 1, listOf(7, 8)), scalar("Library.lockLibrary"), integer)
            assertEquals(AidokuLock.Unknown, aidoku(plistOf(objects)).snapshot.locks.library)
        }
    }
}
