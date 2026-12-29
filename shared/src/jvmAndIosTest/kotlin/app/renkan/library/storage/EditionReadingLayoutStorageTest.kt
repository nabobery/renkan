package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.backup.ByteInput
import app.renkan.backup.CopyLimits
import app.renkan.backup.RenkanCopy
import app.renkan.backup.RenkanFormat
import app.renkan.backup.TestDecisionHash
import app.renkan.backup.bytesOf
import app.renkan.backup.manual
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

class EditionReadingLayoutStorageTest {
    private val at = Instant.fromEpochSeconds(1_000)
    private val rightToLeftTwoPages = ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft)
    private val leftToRightSingle = ReadingLayout(ReadingMode.SinglePage, ReadingDirection.LeftToRight)

    private suspend fun LibraryDatabase.add(name: String): ChapterImportResult = write {
        it.importEdition(
            LocalEditionImport(
                seriesTitle = name,
                editionName = null,
                containerReference = name,
                chapters = listOf(LocalChapterImport("$name/1.cbz", "1", null, pagesNamed("1.png", "2.png"))),
            ),
        )
    }.chapters.single()

    private suspend fun LibraryDatabase.editionOf(chapter: ChapterImportResult): EditionId =
        checkNotNull(read { it.chapterEdition(chapter.chapterId) })

    private fun readingState(path: String) = withRawConnection(path) { connection ->
        listOf("reading_progress", "chapter_completion", "reading_history", "edition").flatMap { table ->
            connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table|$it" }
        }
    }

    private fun layouts(path: String) = withRawConnection(path) { it.rows("SELECT * FROM edition_reading_layout ORDER BY edition_id") }

    @Test
    fun aLayoutIsSetReplacedAndClearedWithoutChangingReadingState() = libraryTest { path ->
        val edition = withLibrary(path) { db ->
            val chapter = db.add("Layouts")
            val revision = db.read { it.manifestRevisions(chapter.chapterId).last() }
            val position = ReadingPosition(PageAnchor(revision.pages[1].id, 0.25), ReadingMode.Continuous, ReadingDirection.TopToBottom)
            db.write { it.saveReadingPosition(ReadingPositionUpdate(chapter.chapterId, 0, revision.id, position, completed = true, readAt = at)) }
            val edition = checkNotNull(db.read { it.chapterEdition(chapter.chapterId) })
            assertNull(db.read { it.readingLayout(edition) })
            edition
        }
        val before = readingState(path)
        assertEquals(emptyList(), layouts(path))

        withLibrary(path) { db -> db.write { it.setReadingLayout(edition, rightToLeftTwoPages) } }
        withLibrary(path) { db -> assertEquals(rightToLeftTwoPages, db.read { it.readingLayout(edition) }) }
        assertEquals(listOf("${edition.value}|two_pages|right_to_left"), layouts(path))
        assertEquals(before, readingState(path))

        withLibrary(path) { db -> db.write { it.setReadingLayout(edition, leftToRightSingle) } }
        withLibrary(path) { db -> assertEquals(leftToRightSingle, db.read { it.readingLayout(edition) }) }
        assertEquals(listOf("${edition.value}|single_page|left_to_right"), layouts(path))
        assertEquals(before, readingState(path))

        withLibrary(path) { db ->
            db.write { it.clearReadingLayout(edition) }
            assertNull(db.read { it.readingLayout(edition) })
            db.write { it.clearReadingLayout(edition) }
        }
        assertEquals(emptyList(), layouts(path))
        assertEquals(before, readingState(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun eachEditionKeepsItsOwnLayoutAndContinuousReadsTopToBottom() = libraryTest { path ->
        withLibrary(path) { db ->
            val one = db.editionOf(db.add("One"))
            val two = db.editionOf(db.add("Two"))
            val continuous = ReadingLayout(ReadingMode.Continuous, ReadingDirection.TopToBottom)
            db.write {
                it.setReadingLayout(one, continuous)
                it.setReadingLayout(two, rightToLeftTwoPages)
            }
            db.write { it.clearReadingLayout(two) }
            assertEquals(continuous, db.read { it.readingLayout(one) })
            assertNull(db.read { it.readingLayout(two) })
        }
        for (direction in listOf(ReadingDirection.LeftToRight, ReadingDirection.RightToLeft)) {
            assertFailsWith<IllegalArgumentException> { ReadingLayout(ReadingMode.Continuous, direction) }
        }
        for (mode in listOf(ReadingMode.SinglePage, ReadingMode.TwoPages)) for (direction in ReadingDirection.entries) {
            assertEquals(direction, ReadingLayout(mode, direction).direction)
        }
    }

    @Test
    fun aMissingEditionIsRefusedAndARemovedOneKeepsItsLayout() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.editionOf(db.add("Removed"))
            assertFailsWith<LibraryStaleStateException> { db.write { it.setReadingLayout(EditionId("missing"), leftToRightSingle) } }
            assertNull(db.read { it.readingLayout(EditionId("missing")) })

            db.write { it.setReadingLayout(edition, rightToLeftTwoPages) }
            db.write { it.removeEdition(edition, at) }
            assertEquals(rightToLeftTwoPages, db.read { it.readingLayout(edition) })
            db.write { it.restoreEdition(edition) }
            assertEquals(rightToLeftTwoPages, db.read { it.readingLayout(edition) })
        }
        assertEquals(1, layouts(path).size)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRenkanCopyLeavesLayoutsBehindAndRecoveringOneKeepsThoseOfTheTarget() = libraryTest { path ->
        val limits = SnapshotLimits(500, 50_000)
        val all = BackupSelection(notes = true, searches = true)
        val format = RenkanFormat(CopyLimits(100_000, 10_000, limits), ::TestDecisionHash)
        val edition = withLibrary(path) { db ->
            val edition = db.editionOf(db.add("Copied"))
            val withoutLayout = db.backupSnapshot(limits, all)
            db.write { it.setReadingLayout(edition, rightToLeftTwoPages) }
            assertEquals(withoutLayout, db.backupSnapshot(limits, all))
            edition
        }
        val copy = format.read(ByteInput(format.bytesOf(RenkanCopy(manual, withLibrary(path) { it.backupSnapshot(limits, all) }))))

        val target = "$path-target"
        val attempt = RecoveryAttempt("recover", Sha256("a".repeat(64)))
        withLibrary(target) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, copy, limits, at))
            assertEquals(edition, db.read { r -> r.series().flatMap { r.editions(it.id) }.single().id })
            assertNull(db.read { it.readingLayout(edition) })
        }
        assertEquals(emptyList(), layouts(target))

        withLibrary(path) { db ->
            assertEquals(RecoveryResult.Occupied, db.recover(attempt.copy(id = "again"), copy, limits, at))
            assertEquals(rightToLeftTwoPages, db.read { it.readingLayout(edition) })
        }
        assertEquals(emptyList(), integrityProblems(target))
    }
}
