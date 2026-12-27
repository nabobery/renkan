package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.activation.Sha256
import app.renkan.backup.RenkanCopy
import app.renkan.backup.manual
import app.renkan.catalog.PackageFormat
import app.renkan.library.Agreement
import app.renkan.library.storage.SourceLinkFixture.linkWrite
import app.renkan.source.SourceQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

class ReconnectionTest {
    private val limits = SnapshotLimits(500, 50_000)
    private val selection = BackupSelection(notes = true, searches = true)
    private val attempt = RecoveryAttempt("recover", Sha256("a".repeat(64)))
    private val listing = SourceLinkFixture.listing(listOf("/new/b", "/new/a"), seriesKey = "/new/title").let {
        it.copy(chapters = it.chapters.map { chapter -> chapter.copy(groups = listOf("B", "New")) })
    }
    private val keys = listOf("old-a", "old-b").map(SourceLinkFixture::book)

    private class Recovered(
        val edition: EditionId,
        val other: EditionId,
        val chapters: List<ChapterId>,
        val source: SourceTicket,
        val alternate: SourceTicket,
    ) {
        val match get() = mapOf(chapters[0] to "/new/a", chapters[1] to "/new/b")
    }

    private suspend fun recover(path: String, added: Boolean = true): Recovered {
        val old = "$path-old"
        val title = SourceLinkFixture.title(
            added = added,
            chapters = listOf(
                SourceLinkFixture.chapter(keys[0], reading = ImportedReadingFacts(isRead = false, lastPage = 2)),
                SourceLinkFixture.chapter(keys[1], reading = ImportedReadingFacts(isRead = true, isBookmarked = true)),
            ),
        )
        val edition = SourceLinkFixture.restore(old, listOf(title)).values.single()
        val (one, two) = SourceLinkFixture.addSources(old)
        val original = SourceLinkFixture.listing(keys, title = "Imported title").let { listed ->
            listed.copy(chapters = listed.chapters.map { it.copy(groups = listOf("A", "B")) })
        }
        val (other, rows) = withLibrary(old) { db ->
            val other = db.write { writer ->
                val ticket = writer.remote.sourceTicket(one)
                writer.remote.linkImportedEdition(writer.linkWrite(ticket, edition, ImportFixture.collection, original))
                val chapter = writer.chapters(edition).first().id
                val revision = writer.remote.storePages(ticket, chapter, null, 6)
                writer.markRead(chapter, revision.id, 0)
                writer.saveReadingPosition(
                    ReadingPositionUpdate(
                        chapter, 0, revision.id,
                        ReadingPosition(PageAnchor(revision.pages.first().id, 0.125), ReadingMode.SinglePage, ReadingDirection.RightToLeft),
                        furthest = PageAnchor(revision.pages.last().id, 0.875), readAt = ImportFixture.at,
                    ),
                )
                writer.remote.saveSearch(one, "Saved", SourceQuery.Search("private"))
                writer.remote.keepForReading(writer.remote.sourceTicket(two), original, SourceLinkFixture.at)
            }
            other to db.backupSnapshot(limits, selection)
        }
        val (first, second) = SourceLinkFixture.addSources(path)
        return withLibrary(path) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
            db.read { reader ->
                assertNull(reader.remote.remoteEdition(edition))
                assertNull(reader.remote.remoteEdition(other))
                assertFalse(reader.hasFileBindings())
                val chapters = reader.chapters(edition).map { it.id }
                assertNull(reader.claimedPlace(chapters.first()))
                Recovered(edition, other, chapters, reader.remote.sourceTicket(first), reader.remote.sourceTicket(second))
            }
        }
    }

    private fun stored(path: String) = withRawConnection(path) { connection ->
        connection.texts("SELECT name FROM sqlite_schema WHERE type = 'table' ORDER BY name").flatMap { table ->
            connection.rows("SELECT rowid, * FROM $table ORDER BY rowid").map { "$table|$it" }
        }
    }

    @Test
    fun confirmationAloneConnectsTheSelectedEditionAndPreservesClaimsAndOrigins() = libraryTest { path ->
        val seed = recover(path)
        val before = stored(path)
        val rows = withLibrary(path) { db ->
            val cancelled = Agreement()
            val abandoned = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, cancelled)
            cancelled.end()
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(abandoned) }
            val keys = seed.match.toMutableMap()
            val chosen = db.reviewReconnection(seed.edition, seed.source, listing, keys, Agreement())
            keys.clear()
            assertEquals(before, stored(path))
            val rows = db.backupSnapshot(limits, selection)
            val different = db.reviewReconnection(seed.edition, seed.source, listing, seed.match.mapValues { (_, key) ->
                if (key == "/new/a") "/new/b" else "/new/a"
            }, Agreement())
            assertEquals(ReconnectionResult.Reconnected, db.confirmReconnection(chosen))
            val connected = stored(path)
            assertEquals(ReconnectionResult.AlreadyReconnected, db.confirmReconnection(chosen))
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(different) }
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(abandoned) }
            assertEquals(connected, stored(path))
            rows
        }
        withLibrary(path) { db ->
            db.read { reader ->
                val connected = reader.remote.remoteEdition(seed.edition)!!
                assertEquals(seed.source.sourceId, connected.sourceId)
                assertEquals("/new/title", connected.seriesKey)
                assertEquals(seed.match, reader.remote.remoteChapters(seed.edition).associate { it.chapterId to it.key })
                val chapters = reader.remote.remoteChapters(seed.edition)
                assertEquals(seed.chapters.reversed(), chapters.map { it.chapterId })
                assertEquals(listOf("B", "New"), chapters.first().groups)
                assertNull(reader.remote.remoteEdition(seed.other))
                assertTrue(reader.remote.savedSearches(seed.source.sourceId).isEmpty())
                assertFalse(reader.hasFileBindings())
                assertTrue(reader.isBookmarked(seed.chapters.last()))
                assertNull(reader.claimedPlace(seed.chapters.first()))
            }
            val after = db.backupSnapshot(limits, selection)
            for (kind in BackupTable.entries) {
                val original = rows.filter { it.kind == kind }
                val current = after.filter { it.kind == kind }
                if (kind in setOf(BackupTable.RemoteEdition, BackupTable.Search, BackupTable.RemoteChapter, BackupTable.RemoteGroup)) continue
                assertEquals(original.toSet(), current.toSet(), kind.name)
                assertEquals(original.size, current.size)
            }
            fun untouched(rows: List<BackupRow>) = rows.filter {
                when (it.kind) {
                    BackupTable.RemoteChapter -> it["edition_id"] == seed.other.value
                    BackupTable.RemoteGroup -> it["chapter_id"] !in seed.chapters.map { chapter -> chapter.value }
                    else -> false
                }
            }
            assertEquals(untouched(rows), untouched(after))
            val origins = after.filter { it.kind == BackupTable.RemoteEdition }.associate { it["edition_id"] to it["origin"] }
            assertEquals(2, origins.values.toSet().size)
            assertEquals(origins.getValue(seed.edition.value), after.single { it.kind == BackupTable.Search }["origin"])
            assertFalse("/new/" in after.joinToString())
            withLibrary("$path-next") { next ->
                assertEquals(RecoveryResult.Applied, next.recover(attempt, RenkanCopy(manual, after), limits, ImportFixture.at))
                assertEquals(after, next.backupSnapshot(limits, selection))
                assertNull(next.read { it.remote.remoteEdition(seed.edition) })
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun partialAmbiguousAndStaleMatchesNeverWrite() = libraryTest { path ->
        val seed = recover(path)
        withLibrary(path) { db ->
            val before = stored(path)
            val (a, b) = seed.chapters
            for (keys in listOf(emptyMap(), mapOf(a to "/new/a"), mapOf(a to "/new/a", b to "/new/a"), mapOf(a to "/new/a", b to "absent"))) {
                assertFailsWith<LibraryStaleStateException> {
                    db.reviewReconnection(seed.edition, seed.source, listing, keys, Agreement())
                }
            }
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            assertEquals(before, stored(path))
            db.write { it.remote.endPermission(seed.source.sourceId) }
            val changed = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(match) }
            assertEquals(changed, stored(path))
            val stale = db.reviewReconnection(seed.edition, seed.alternate, listing, seed.match, Agreement())
            db.write { it.removeEdition(seed.edition, SourceLinkFixture.last) }
            val removed = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(stale) }
            assertEquals(removed, stored(path))
        }
    }

    @Test
    fun confirmationKeepsSameNamedLiveAndInactiveSearchesWithTheirOwnOrigins() = libraryTest { path ->
        val seed = recover(path)
        withLibrary(path) { db ->
            val otherKeys = db.read { it.chapters(seed.other).map { c -> c.id }.zip(listing.chapters.map { c -> c.key }).toMap() }
            val otherListing = listing.copy(seriesKey = "/different")
            val conflict = db.reviewReconnection(seed.other, seed.source, otherListing, otherKeys, Agreement())
            db.confirmReconnection(db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement()))
            val before = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(conflict) }
            assertEquals(before, stored(path))
            val extra = db.write { it.remote.keepForReading(seed.source, otherListing, SourceLinkFixture.last) }
            db.write { it.remote.saveSearch(seed.source.sourceId, "Saved", SourceQuery.Search("new device")) }
            val rows = db.backupSnapshot(limits, selection)
            val origins = rows.filter { it.kind == BackupTable.RemoteEdition }.associate { it["edition_id"] to it["origin"] }
            assertEquals(3, origins.values.toSet().size)
            val searches = rows.filter { it.kind == BackupTable.Search }.associate { it["query"] to it["origin"] }
            assertEquals(origins.getValue(seed.edition.value), searches.getValue("private"))
            assertEquals(origins.getValue(extra.value), searches.getValue("new device"))
            withLibrary("$path-more") { next ->
                assertEquals(RecoveryResult.Applied, next.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
                assertEquals(rows, next.backupSnapshot(limits, selection))
            }
        }
    }

    @Test
    fun emptyEditionsRequireIndividualConfirmationAndCannotSplitTheirOrigin() = libraryTest { path ->
        val old = "$path-old"
        val source = SourceLinkFixture.addSources(old).first()
        val (editions, rows) = withLibrary(old) { db ->
            val editions = db.write { writer ->
                val ticket = writer.remote.sourceTicket(source)
                listOf("one", "two").map { key ->
                    val empty = SourceLinkFixture.listing(emptyList(), seriesKey = key)
                    writer.remote.addEdition(ticket, empty, SourceLinkFixture.at).editionId
                }
            }
            editions to db.backupSnapshot(limits)
        }
        val (first, second) = SourceLinkFixture.addSources(path)
        withLibrary(path) { db ->
            assertEquals(RecoveryResult.Applied, db.recover(attempt, RenkanCopy(manual, rows), limits, ImportFixture.at))
            val (one, two) = editions
            val ticket = db.read { it.remote.sourceTicket(first) }
            val other = db.read { it.remote.sourceTicket(second) }
            val sibling = listing.copy(seriesKey = "/sibling")
            val before = stored(path)
            val match = db.reviewReconnection(one, ticket, listing, emptyMap(), Agreement())
            val split = db.reviewReconnection(two, other, sibling, emptyMap(), Agreement())
            assertEquals(before, stored(path))
            db.confirmReconnection(match)
            assertEquals(first, db.read { it.remote.remoteEdition(one)?.sourceId })
            assertTrue(db.read { it.chapters(one).isEmpty() })
            assertNull(db.read { it.remote.remoteEdition(two) })
            val connected = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(split) }
            assertEquals(connected, stored(path))
            db.confirmReconnection(db.reviewReconnection(two, ticket, sibling, emptyMap(), Agreement()))
            assertEquals(first, db.read { it.remote.remoteEdition(two)?.sourceId })
        }
    }

    @Test
    fun refreshAndAddRespectPreviouslyImportedFactsAndMembership() = libraryTest { path ->
        val seed = recover(path, added = false)
        withLibrary(path) { db ->
            db.confirmReconnection(db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement()))
            val old = db.read { Triple(it.series(), it.edition(seed.edition), it.chapters(seed.edition)) }
            val refreshed = listing.copy(seriesTitle = "Changed", editionName = "Changed", chapters = listing.chapters.map { it.copy(number = "100") })
            db.write { it.remote.refreshEdition(it.remote.beginOpening(seed.edition), refreshed, SourceLinkFixture.last) }
            assertEquals(old, db.read { Triple(it.series(), it.edition(seed.edition), it.chapters(seed.edition)) })
            assertFailsWith<ImportedEditionException> {
                db.write { it.remote.addEdition(seed.source, refreshed, SourceLinkFixture.last) }
            }
            assertFalse(db.read { it.edition(seed.edition)!!.added })
        }
    }

    @Test
    fun aResetHiddenTitleOrNewOwnerInvalidatesTheChoice() = libraryTest { path ->
        val seed = recover(path)
        withLibrary(path) { db ->
            suspend fun review(category: CategoryId? = null) =
                db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement(), category)

            suspend fun rejected(match: ReviewedReconnection) {
                val before = stored(path)
                assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(match) }
                assertEquals(before, stored(path))
            }

            val first = review()
            db.write { it.resetReading(seed.chapters.first(), 0) }
            rejected(first)
            val visible = review()
            val private = db.write {
                val category = it.createCategory("Private")
                it.setCategoryMembership(seed.edition, category, true)
                it.setCategoryHidden(category, true)
                category
            }
            rejected(visible)
            assertFailsWith<LibraryStaleStateException> { review() }
            val hidden = review(private)
            db.write { it.remote.keepForReading(seed.source, listing, SourceLinkFixture.last) }
            rejected(hidden)
        }
    }

    @Test
    fun theReviewCannotGrantASiteOrBeUsedInAnotherLibrary() = libraryTest { path ->
        val seed = recover(path)
        withLibrary(path) { db ->
            val before = stored(path)
            assertFailsWith<LibraryStaleStateException> {
                db.reviewReconnection(
                    seed.edition, seed.source, listing, seed.match, Agreement(),
                    sites = setOf(checkNotNull(SiteOrigin.of("https://other.example"))),
                )
            }
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            withLibrary(path) { reopened ->
                assertFailsWith<LibraryStaleStateException> { reopened.confirmReconnection(match) }
            }
            assertEquals(before, stored(path))
        }
    }

    @Test
    fun losingAnApprovedSiteAfterReviewLeavesTheEditionDisconnected() = libraryTest { path ->
        val seed = recover(path)
        val site = checkNotNull(SiteOrigin.of("https://other.example"))
        withLibrary(path) { db ->
            val ticket = db.write { writer ->
                val server = checkNotNull(writer.remote.source(seed.source.sourceId))
                val website = writer.remote.addSource(
                    server.configuration.copy(server = null),
                    SourceOrigin(checkNotNull(server.repositoryId), server.signer),
                    server.labels, setOf(site),
                )
                writer.remote.sourceTicket(website)
            }
            val match = db.reviewReconnection(seed.edition, ticket, listing, seed.match, Agreement(), sites = setOf(site))
            db.write { it.remote.removeSite(ticket.sourceId, site) }
            val revoked = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(match) }
            assertEquals(revoked, stored(path))
        }
    }

    @Test
    fun cancellationAfterStoringLiveChaptersRollsBackTheTransfer() = libraryTest { path ->
        val seed = recover(path)
        val job = Job()
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection {
                val connection = BundledSQLiteDriver().open(fileName)
                return object : SQLiteConnection by connection {
                    override fun prepare(sql: String): SQLiteStatement {
                        if (sql.startsWith("DELETE FROM disconnected_remote_edition ")) job.cancel()
                        return connection.prepare(sql)
                    }
                }
            }
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            val before = stored(path)
            assertFailsWith<CancellationException> { withContext(job) { db.confirmReconnection(match) } }
            assertTrue(job.isCancelled)
            assertEquals(before, stored(path))
        }
    }

    @Test
    fun cancellationAtCommitStillReportsTheStoredMatch() = libraryTest { path ->
        val seed = recover(path)
        val job = Job()
        val agreement = Agreement()
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, agreement)
            driver.atCommit = {
                job.cancel()
                agreement.end()
            }
            var returned: ReconnectionResult? = null
            try {
                withContext(job) {
                    returned = db.confirmReconnection(match)
                }
            } catch (cancelled: CancellationException) {
                assertTrue(job.isCancelled)
            }
            assertTrue(job.isCancelled)
            assertFalse(agreement.active)
            assertEquals(seed.match, db.read { it.remote.remoteChapters(seed.edition).associate { c -> c.chapterId to c.key } })
            assertEquals(ReconnectionResult.Reconnected, returned)
            assertEquals(ReconnectionResult.AlreadyReconnected, db.confirmReconnection(match))
        }
    }

    @Test
    fun aLostCommitAnswerIsReadBackWithoutRepeatingTheTransfer() = libraryTest { path ->
        val seed = recover(path)
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            driver.afterCommit = { error("Lost answer") }
            assertEquals(ReconnectionResult.Reconnected, db.confirmReconnection(match))
            assertNull(driver.afterCommit)
            assertEquals(seed.match, db.read { it.remote.remoteChapters(seed.edition).associate { c -> c.chapterId to c.key } })
        }
    }

    @Test
    fun aFailedReadBackLeavesOnlyTheOutcomeToCheck() = libraryTest { path ->
        val seed = recover(path)
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            driver.writes = 0
            driver.afterCommit = { driver.failNextRead = true }
            assertEquals(ReconnectionResult.Unknown, db.confirmReconnection(match))
            assertEquals(ReconnectionResult.AlreadyReconnected, db.confirmReconnection(match))
            assertEquals(1, driver.writes)
            assertEquals(seed.match, db.read { it.remote.remoteChapters(seed.edition).associate { c -> c.chapterId to c.key } })
        }
    }

    private class CommitDriver : SQLiteDriver {
        var writes = 0
        var failNextRead = false
        var atCommit: (() -> Unit)? = null
        var afterCommit: (() -> Unit)? = null

        override fun open(fileName: String): SQLiteConnection {
            val connection = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by connection {
                override fun prepare(sql: String): SQLiteStatement {
                    if (sql == "BEGIN IMMEDIATE") writes++
                    if (sql == "BEGIN DEFERRED" && failNextRead) {
                        failNextRead = false
                        error("Read unavailable")
                    }
                    val statement = connection.prepare(sql)
                    if (sql != "COMMIT") return statement
                    return object : SQLiteStatement by statement {
                        override fun step(): Boolean {
                            atCommit?.also { atCommit = null }?.invoke()
                            val result = statement.step()
                            afterCommit?.also { afterCommit = null }?.invoke()
                            return result
                        }
                    }
                }
            }
        }
    }

    @Test
    fun aSkippedDeleteCannotLeaveBothLiveAndDisconnectedRows() = libraryTest { path ->
        val seed = recover(path)
        rawExecute(path, "CREATE TRIGGER skipped BEFORE DELETE ON disconnected_remote_edition BEGIN SELECT RAISE(IGNORE); END")
        withLibrary(path) { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            val before = stored(path)
            assertFailsWith<LibraryStaleStateException> { db.confirmReconnection(match) }
            assertEquals(before, stored(path))
        }
    }

    @Test
    fun aFailureWhileMovingChaptersRollsBackKeysAndClaims() = libraryTest { path ->
        val seed = recover(path)
        rawExecute(path, "CREATE TRIGGER no_move BEFORE DELETE ON disconnected_remote_chapter BEGIN SELECT RAISE(ABORT, 'stop'); END")
        withLibrary(path) { db ->
            val match = db.reviewReconnection(seed.edition, seed.source, listing, seed.match, Agreement())
            val before = stored(path)
            assertFailsWith<SQLiteException> { db.confirmReconnection(match) }
            assertEquals(before, stored(path))
        }
    }
}
