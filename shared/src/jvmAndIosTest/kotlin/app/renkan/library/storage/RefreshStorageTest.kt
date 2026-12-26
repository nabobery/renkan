package app.renkan.library.storage

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.ExportChoices
import app.renkan.library.refresh.RefreshCandidate
import app.renkan.library.refresh.planRefresh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class RefreshStorageTest {
    private val at = Instant.fromEpochMilliseconds(1_700_000_000_000)

    private suspend fun LibraryDatabase.add(name: String): EditionId = write {
        it.importEdition(
            LocalEditionImport(
                seriesTitle = name,
                editionName = null,
                containerReference = name,
                chapters = listOf(LocalChapterImport("$name/1.cbz", "1", null, pagesNamed("1.png"))),
            ),
        ).editionId
    }

    private fun runs(path: String) = withRawConnection(path) { it.rows("SELECT id, trigger, started_at, finished_at, notified FROM refresh_run ORDER BY id") }

    private fun results(path: String) = withRawConnection(path) { it.rows("SELECT run_id, outcome, new_chapters FROM refresh_result ORDER BY run_id, rowid") }

    @Test
    fun beginningStartsOneRunAndReturnsTheUnfinishedOneAfterwards() = libraryTest { path ->
        val first = withLibrary(path) { db ->
            assertNull(db.read { it.refresh.unfinishedRun() })
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }
            assertEquals(RefreshRun(RefreshRunId(1), RefreshTrigger.Scheduled, at, finishedAt = null, notified = false), run)
            assertEquals(run, db.write { it.refresh.beginRun(RefreshTrigger.Manual, at + 5.minutes) })
            run
        }
        withLibrary(path) { db ->
            assertEquals(first, db.read { it.refresh.unfinishedRun() })
            assertEquals(first, db.write { it.refresh.beginRun(RefreshTrigger.Manual, at + 10.minutes) })
            assertNull(db.read { it.refresh.latestFinishedRun() })
        }
        assertEquals(listOf("1|scheduled|${at.toEpochMilliseconds()}|NULL|0"), runs(path))
    }

    @Test
    fun aTitleKeepsItsFirstResultInARun() = libraryTest { path ->
        withLibrary(path) { db ->
            val one = db.add("One")
            val two = db.add("Two")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at) }.id

            assertTrue(db.write { it.refresh.record(run, RefreshResult(two, RefreshOutcome.Refreshed, newChapters = 3)) })
            assertFalse(db.write { it.refresh.record(run, RefreshResult(two, RefreshOutcome.Refreshed, newChapters = 0)) })
            assertFalse(db.write { it.refresh.record(run, RefreshResult(two, RefreshOutcome.SourceFailed)) })
            assertTrue(db.write { it.refresh.record(run, RefreshResult(one, RefreshOutcome.ListingRefused)) })

            assertEquals(
                listOf(RefreshResult(two, RefreshOutcome.Refreshed, 3), RefreshResult(one, RefreshOutcome.ListingRefused, 0)),
                db.read { it.refresh.results(run) },
            )
            assertEquals(emptyList(), db.read { it.refresh.latestResults() })
        }
        assertEquals(listOf("1|refreshed|3", "1|listing_refused|0"), results(path))
    }

    @Test
    fun everyOutcomeIsStoredAndReadBack() = libraryTest { path ->
        withLibrary(path) { db ->
            val editions = RefreshOutcome.entries.map { db.add(it.name) }
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            val expected = RefreshOutcome.entries.zip(editions) { outcome, edition ->
                RefreshResult(edition, outcome, if (outcome == RefreshOutcome.Refreshed) 2 else 0)
            }
            db.write { writer -> expected.forEach { writer.refresh.record(run, it) } }

            assertEquals(expected, db.read { it.refresh.results(run) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun onlyARefreshedTitleHasNewChapters() {
        assertFailsWith<IllegalArgumentException> { RefreshResult(EditionId("e"), RefreshOutcome.Skipped, newChapters = 1) }
        assertFailsWith<IllegalArgumentException> { RefreshResult(EditionId("e"), RefreshOutcome.Refreshed, newChapters = -1) }
        assertFailsWith<IllegalArgumentException> { RefreshRunId(0) }
        assertEquals(0, RefreshResult(EditionId("e"), RefreshOutcome.Refreshed).newChapters)
    }

    @Test
    fun resultsGoOnlyToAnUnfinishedRunAndAnExistingEdition() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at) }.id

            assertFailsWith<LibraryStaleStateException> {
                db.write { it.refresh.record(run, RefreshResult(EditionId("missing"), RefreshOutcome.Skipped)) }
            }
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.refresh.record(RefreshRunId(9), RefreshResult(edition, RefreshOutcome.Skipped)) }
            }
            db.write { it.refresh.finishRun(run, at) }
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 1)) }
            }
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.finishRun(RefreshRunId(9), at) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.markNotified(RefreshRunId(9)) } }
        }
        assertEquals(emptyList(), results(path))
    }

    @Test
    fun finishingKeepsTheLatestFinishedRunAndTheUnfinishedOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val first = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            db.write { it.refresh.record(first, RefreshResult(edition, RefreshOutcome.Refreshed, 2)) }
            assertTrue(db.write { it.refresh.finishRun(first, at + 1.minutes) })

            val second = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at + 2.minutes) }.id
            assertNotEquals(first, second)
            db.write { it.refresh.record(second, RefreshResult(edition, RefreshOutcome.SourceFailed)) }
            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 2)), db.read { it.refresh.latestResults() })
            assertEquals(2, runs(path).size)

            assertTrue(db.write { it.refresh.finishRun(second, at + 3.minutes) })
            assertFalse(db.write { it.refresh.finishRun(second, at + 4.minutes) })
            assertEquals(second, db.read { it.refresh.latestFinishedRun() }?.id)
            assertEquals(at + 3.minutes, db.read { it.refresh.latestFinishedRun() }?.finishedAt)
            assertEquals(emptyList(), db.read { it.refresh.results(first) })
            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.SourceFailed)), db.read { it.refresh.latestResults() })

            val third = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at + 5.minutes) }.id
            assertEquals(3, third.value)
            assertEquals(second, db.read { it.refresh.latestFinishedRun() }?.id)
        }
        assertEquals(2, runs(path).size)
        assertEquals(listOf("2|source_failed|0"), results(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aRunFinishedBeforeItsStartFinishesAtItsStart() = libraryTest { path ->
        withLibrary(path) { db ->
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at) }.id
            db.write { it.refresh.finishRun(run, at - 30.minutes) }

            assertEquals(at, db.read { it.refresh.latestFinishedRun() }?.finishedAt)
        }
    }

    @Test
    fun aRunThePersonStartedIsNotifiedWhenItFinishes() = libraryTest { path ->
        withLibrary(path) { db ->
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at) }.id
            assertFalse(db.read { it.refresh.unfinishedRun() }!!.notified)

            assertTrue(db.write { it.refresh.finishRun(run, at) })

            assertTrue(db.read { it.refresh.latestFinishedRun() }!!.notified)
            assertFalse(db.write { it.refresh.markNotified(run) })
        }
    }

    @Test
    fun aRunIsNotifiedOnceAndOnlyOnceFinished() = libraryTest { path ->
        val run = withLibrary(path) { db ->
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            assertFalse(db.write { it.refresh.markNotified(run) })
            assertFalse(db.read { it.refresh.unfinishedRun() }!!.notified)

            db.write { it.refresh.finishRun(run, at) }
            assertFalse(db.read { it.refresh.latestFinishedRun() }!!.notified)
            assertTrue(db.write { it.refresh.markNotified(run) })
            run
        }
        withLibrary(path) { db ->
            assertTrue(db.read { it.refresh.latestFinishedRun() }!!.notified)
            assertFalse(db.write { it.refresh.markNotified(run) })
        }
        assertEquals(listOf("1|scheduled|${at.toEpochMilliseconds()}|${at.toEpochMilliseconds()}|1"), runs(path))
    }

    @Test
    fun anInterruptedRunResumesWithTheResultsItCommitted() = libraryTest { path ->
        val instance = SourceInstanceId("instance")
        withLibrary(path) { db ->
            val one = db.add("One")
            val two = db.add("Two")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            db.write { it.refresh.record(run, RefreshResult(one, RefreshOutcome.Refreshed, 1)) }
            assertFailsWith<IllegalStateException> {
                db.write {
                    it.refresh.record(run, RefreshResult(two, RefreshOutcome.Refreshed, 4))
                    error("the listing could not be stored")
                }
            }
        }
        withLibrary(path) { db ->
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Manual, at + 1.minutes) }
            assertEquals(RefreshTrigger.Scheduled, run.trigger)
            val recorded = db.read { it.refresh.results(run.id) }.map { it.editionId }.toSet()
            val editions = db.read { r -> r.series().flatMap { r.editions(it.id) }.map { it.id } }
            val plan = planRefresh(
                editions.map { RefreshCandidate(it, instance, added = true, removed = false, excluded = false) },
                includedHidden = emptySet(),
                recorded = recorded,
            )

            assertEquals(listOf(editions[1]), plan.single().editions)
        }
        assertEquals(listOf("1|refreshed|1"), results(path))
    }

    @Test
    fun anExclusionOutlivesRemovingItsEditionAndIsRefusedOutsideTheLibrary() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val other = db.add("Two")
            db.write { it.refresh.setExcluded(edition, true) }
            db.write { it.refresh.setExcluded(edition, true) }
            assertTrue(db.read { it.refresh.isExcluded(edition) })
            assertFalse(db.read { it.refresh.isExcluded(other) })
            assertEquals(setOf(edition), db.read { it.refresh.exclusions() })

            db.write { it.removeEdition(edition, at) }
            assertTrue(db.read { it.refresh.isExcluded(edition) })
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.setExcluded(edition, true) } }
            db.write { it.restoreEdition(edition) }
            assertTrue(db.read { it.refresh.isExcluded(edition) })

            db.write { it.removeEdition(edition, at) }
            db.write { it.refresh.setExcluded(edition, false) }
            assertFalse(db.read { it.refresh.isExcluded(edition) })
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.setExcluded(EditionId("missing"), true) } }
            db.write { it.refresh.setExcluded(EditionId("missing"), false) }
        }
        assertEquals(0, withRawConnection(path) { it.long("SELECT count(*) FROM refresh_exclusion") })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun exclusionsOfEditionsOnlyReadFromASourceAreRefused() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val outside = withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }.editionId
        }
        rawExecute(path, "UPDATE remote_edition SET added = 0")

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.setExcluded(outside, true) } }
            assertFalse(db.read { it.refresh.isExcluded(outside) })
        }
    }

    @Test
    fun aTitleRemovedDuringARunCanOnlyBeSkipped() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            db.write { it.removeEdition(edition, at) }

            for (outcome in RefreshOutcome.entries - RefreshOutcome.Skipped) {
                val result = RefreshResult(edition, outcome, if (outcome == RefreshOutcome.Refreshed) 7 else 0)
                assertFailsWith<LibraryStaleStateException>(outcome.name) { db.write { it.refresh.record(run, result) } }
            }
            assertTrue(db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Skipped)) })
            assertFalse(db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Skipped)) })
            assertFalse(db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 7)) })

            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Skipped)), db.read { it.refresh.results(run) })
        }
        assertEquals(listOf("1|skipped|0"), results(path))
    }

    @Test
    fun aTitleOnlyReadFromASourceCanOnlyBeSkipped() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val outside = withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }.editionId
        }
        rawExecute(path, "UPDATE remote_edition SET added = 0")

        withLibrary(path) { db ->
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.refresh.record(run, RefreshResult(outside, RefreshOutcome.Refreshed, 1)) }
            }
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.refresh.record(run, RefreshResult(outside, RefreshOutcome.SourceFailed)) }
            }
            assertTrue(db.write { it.refresh.record(run, RefreshResult(outside, RefreshOutcome.Skipped)) })
            assertFalse(db.write { it.refresh.record(run, RefreshResult(outside, RefreshOutcome.Skipped)) })
        }
        assertEquals(listOf("1|skipped|0"), results(path))
    }

    @Test
    fun aTitleRefreshedBeforeItsRemovalKeepsItsResult() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            assertTrue(db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 2)) })
            db.write { it.removeEdition(edition, at) }

            assertFalse(db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Skipped)) })
            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 2)), db.read { it.refresh.results(run) })
        }
    }

    @Test
    fun aRemovedEditionKeepsItsResultUntilALaterRunFinishes() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val run = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at) }.id
            db.write { it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 1)) }
            db.write { it.refresh.finishRun(run, at) }

            db.write { it.removeEdition(edition, at) }
            assertEquals(listOf(RefreshResult(edition, RefreshOutcome.Refreshed, 1)), db.read { it.refresh.latestResults() })

            val next = db.write { it.refresh.beginRun(RefreshTrigger.Scheduled, at + 1.minutes) }.id
            db.write { it.refresh.finishRun(next, at + 2.minutes) }
            assertEquals(emptyList(), db.read { it.refresh.latestResults() })
        }
        assertEquals(emptyList(), results(path))
    }

    @Test
    fun hiddenCategoriesAreIncludedOneByOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val (shelf, box, shown) = db.write { writer ->
                listOf("Shelf", "Box", "Open").map { writer.createCategory(it) }.also { categories ->
                    categories.take(2).forEach { writer.setCategoryHidden(it, true) }
                }
            }
            assertEquals(emptySet(), db.read { it.refresh.includedHiddenCategories() })

            db.write { it.refresh.setHiddenCategoryIncluded(shelf, true) }
            db.write { it.refresh.setHiddenCategoryIncluded(shelf, true) }
            assertEquals(setOf(shelf), db.read { it.refresh.includedHiddenCategories() })
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.setHiddenCategoryIncluded(shown, true) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.refresh.setHiddenCategoryIncluded(CategoryId("missing"), true) } }
            db.write { it.refresh.setHiddenCategoryIncluded(CategoryId("missing"), false) }

            db.write { it.refresh.setHiddenCategoryIncluded(box, true) }
            db.write { it.setCategoryHidden(box, false) }
            assertEquals(setOf(shelf, box), db.read { it.refresh.includedHiddenCategories() })

            db.write { it.deleteCategory(shelf) }
            assertEquals(setOf(box), db.read { it.refresh.includedHiddenCategories() })
            db.write { it.refresh.setHiddenCategoryIncluded(box, false) }
            assertEquals(emptySet(), db.read { it.refresh.includedHiddenCategories() })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aFailedWriteKeepsNoRunExclusionOrIncludedCategory() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add("One")
            val category = db.write { it.createCategory("Shelf").also { id -> it.setCategoryHidden(id, true) } }
            assertFailsWith<IllegalStateException> {
                db.write {
                    val run = it.refresh.beginRun(RefreshTrigger.Manual, at).id
                    it.refresh.record(run, RefreshResult(edition, RefreshOutcome.Refreshed, 1))
                    it.refresh.finishRun(run, at)
                    it.refresh.setExcluded(edition, true)
                    it.refresh.setHiddenCategoryIncluded(category, true)
                    error("later step failed")
                }
            }
        }
        assertEquals(emptyList(), runs(path))
        withRawConnection(path) { db ->
            for (table in listOf("refresh_result", "refresh_exclusion", "refresh_hidden_category")) {
                assertEquals(0, db.long("SELECT count(*) FROM $table"), table)
            }
        }
    }

    @Test
    fun aRefreshReturnsTheChaptersItAddedInTheSourcesOrder() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        withLibrary(path) { db ->
            val edition = db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two")), ImportFixture.at) }.editionId
            suspend fun refresh(vararg keys: String, title: String = "Listed title") = db.write {
                it.remote.refreshEdition(it.remote.beginRefresh(edition), SourceLinkFixture.listing(keys.toList(), title = title), at)
            }
            suspend fun chapter(key: String) = db.read { r -> r.remote.remoteChapters(edition).first { it.key == key }.chapterId }

            assertEquals(RefreshedEdition(emptyList()), refresh("/two", "/one", title = "Renamed"))
            val added = refresh("/four", "/one", "/three").newChapterIds
            assertEquals(listOf(chapter("/four"), chapter("/three")), added)
            // A chapter the source lists again after it dropped it is not new.
            assertEquals(RefreshedEdition(emptyList()), refresh("/two", "/one", "/three", "/four"))
            assertEquals(4, db.read { it.remote.remoteChapters(edition).size })
        }
    }

    @Test
    fun candidatesAreTheTitlesOfSourcesWithWhatDecidesWhetherARunRefreshesThem() = libraryTest { path ->
        val (first, second) = SourceLinkFixture.addSources(path)
        val one = SourceLinkFixture.ticket(path, first)
        val two = SourceLinkFixture.ticket(path, second)
        withLibrary(path) { db ->
            suspend fun add(ticket: SourceTicket, key: String) =
                db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/1"), seriesKey = key), ImportFixture.at) }.editionId
            val kept = add(one, "/kept")
            val excluded = add(one, "/excluded").also { id -> db.write { it.refresh.setExcluded(id, true) } }
            val removed = add(two, "/removed").also { id -> db.write { it.removeEdition(id, at) } }
            val hidden = add(two, "/hidden")
            val read = db.write { it.remote.keepForReading(two, SourceLinkFixture.listing(listOf("/1"), seriesKey = "/read"), ImportFixture.at) }
            val local = db.add("Local")
            val shelf = db.write { writer ->
                val shelf = writer.createCategory("Shelf").also { writer.setCategoryHidden(it, true) }
                val open = writer.createCategory("Open")
                listOf(shelf, open).forEach { writer.setCategoryMembership(hidden, it, true) }
                writer.setCategoryMembership(local, shelf, true)
                shelf
            }

            val expected = listOf(
                RefreshCandidate(kept, first, added = true, removed = false, excluded = false),
                RefreshCandidate(excluded, first, added = true, removed = false, excluded = true),
                RefreshCandidate(removed, second, added = true, removed = true, excluded = false),
                RefreshCandidate(hidden, second, added = true, removed = false, excluded = false, hiddenCategories = setOf(shelf)),
                RefreshCandidate(read, second, added = false, removed = false, excluded = false),
            ).sortedBy { it.editionId.value }
            assertEquals(expected, db.read { it.refresh.candidates() })
            assertEquals(expected.first { it.editionId == hidden }, db.read { it.refresh.candidate(hidden) })
            assertNull(db.read { it.refresh.candidate(local) })
            assertNull(db.read { it.refresh.candidate(EditionId("missing")) })
        }
    }

    @Test
    fun refreshCannotBeReadAfterItsTransaction() = libraryTest { path ->
        withLibrary(path) { db ->
            val reader = db.read { it.refresh }
            val writer = db.write { it.refresh }
            assertFailsWith<IllegalStateException> { reader.unfinishedRun() }
            assertFailsWith<IllegalStateException> { writer.beginRun(RefreshTrigger.Manual, at) }
        }
        assertEquals(emptyList(), runs(path))
    }

    @Test
    fun backupsCopiesAndExportsLeaveRefreshOut() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val limits = SnapshotLimits(rows = 500, textBytes = 50_000)
        val choices = ExportChoices(privatePaths = true, searches = true)
        withLibrary(path) { db ->
            val exported = db.write {
                it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two"), seriesKey = "/series"), ImportFixture.at)
            }.editionId
            val local = db.add("Local")
            val category = db.write { it.createCategory("Shelf").also { id -> it.setCategoryHidden(id, true) } }
            suspend fun export() = db.readExport(ExportScope.Library(profile), exportLimits())
            val rows = db.backupSnapshot(limits, BackupSelection(notes = true, searches = true))
            val exports = AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot }

            db.write {
                val finished = it.refresh.beginRun(RefreshTrigger.Scheduled, at).id
                it.refresh.record(finished, RefreshResult(exported, RefreshOutcome.Refreshed, 2))
                it.refresh.finishRun(finished, at)
                it.refresh.markNotified(finished)
                val unfinished = it.refresh.beginRun(RefreshTrigger.Manual, at).id
                it.refresh.record(unfinished, RefreshResult(local, RefreshOutcome.Skipped))
                it.refresh.setExcluded(local, true)
                it.refresh.setHiddenCategoryIncluded(category, true)
            }

            assertEquals(rows, db.backupSnapshot(limits, BackupSelection(notes = true, searches = true)))
            assertEquals(exports, AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot })
        }
    }
}
