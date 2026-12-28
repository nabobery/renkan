package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.backup.admitted
import app.renkan.backup.generatedSearch
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ImportFixture.attempt
import app.renkan.library.storage.ImportFixture.chapter
import app.renkan.library.storage.ImportFixture.restore
import app.renkan.library.storage.ImportFixture.title
import app.renkan.library.storage.ImportOutcome.Stored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Titles, facts and receipts of a backup imported into an empty library. */
class ImportStorageTest {

    private suspend fun LibraryDatabase.restoreFresh(attempt: ImportAttempt = attempt(), restore: FreshRestore = restore()) =
        write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) }

    private fun LibraryReader.imported(): List<ImportedTitle> =
        series().flatMap { editions(it.id) }.mapNotNull { imports.title(it.id) }

    private suspend fun LibraryDatabase.title(key: String, source: String): ImportedTitle =
        read { reader -> reader.imported().single { it.facts.seriesKey == key && it.facts.sourceKey == source } }

    private suspend fun LibraryDatabase.hiddenNonmember() = title("/same", "0")

    private fun storedCounts(vararg counts: Pair<ImportRecord, Int>): ImportCounts = counts.associate { (record, count) -> record to mapOf(Stored to count) }

    @Test
    fun everyFactComesBackAsTheFileHadItAfterReopening() = libraryTest { path ->
        val receipt = withLibrary(path) { it.restoreFresh() }

        withLibrary(path) { db ->
            db.read { reader ->
                val stored = reader.imported()
                assertEquals(ImportFixture.titles.map { it.facts }, stored.map { it.facts })
                assertEquals(listOf(true, false, true, true), stored.map { it.added })
                assertEquals(listOf("Site ä", null, null, null), stored.map { it.sourceLabel })
                assertEquals(setOf(ImportFixture.collection), stored.map { it.collection }.toSet())
                assertEquals(listOf("Untitled", "Same title", "Same title", "Same title"), reader.series().map { it.title })
                assertEquals(setOf(null), reader.series().map { it.source }.toSet())

                val chapters = reader.imports.chapters(stored.first().editionId)
                val inFile = ImportFixture.detailed.chapters.associate { it.facts.key to it.facts }
                assertEquals(inFile, chapters.associate { it.facts.key to it.facts })
                assertEquals(listOf(0x7FC0_1234, (-0f).toRawBits()), listOf("/1", "/2b").map { key -> chapters.single { it.facts.key == key }.facts.number!!.toRawBits() })
                assertEquals(receipt, reader.imports.receipt(attempt().id))
                assertEquals(listOf(receipt), reader.imports.receipts())
            }
        }
        assertEquals(ImportReceipt(attempt(), ImportFixture.at, ImportFixture.counts), receipt)
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun valuesTheFileLeftOutStayNullAndExplicitZerosStay() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh() }

        withRawConnection(path) { connection ->
            assertEquals(
                listOf("||0|0|0", "NULL|NULL|NULL|NULL|NULL"),
                connection.rows("SELECT title, '', membership_changed_at_s, legacy_viewer, has_details FROM imported_edition WHERE source_key LIKE '-%'")
                    .plus(connection.rows("SELECT author, notes, membership_changed_at_s, legacy_viewer, has_details FROM imported_edition WHERE source_key = '8'")),
            )
            assertEquals(
                listOf("/1|0|NULL|-3|0", "/2a|1|1|0|NULL", "/2b|NULL|NULL|4000000000|NULL", "/3|NULL|NULL|NULL|NULL", "/4|NULL|NULL|NULL|NULL"),
                connection.rows("SELECT chapter_key, read, bookmarked, last_page, read_duration_ms FROM imported_chapter WHERE edition_id = (SELECT edition_id FROM imported_edition WHERE source_key LIKE '-%') ORDER BY chapter_key"),
            )
        }
    }

    @Test
    fun chaptersReadFromTheHighestStoredOrderDownAndThenAsInTheFile() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh() }

        withLibrary(path) { db ->
            val detailed = db.read { it.imported().first() }
            // A missing order counts as 0, as in the other app.
            assertEquals(listOf("/1" to 0, "/2a" to 1, "/2b" to 2, "/3" to 3, "/4" to 4), db.read { it.imports.chapters(detailed.editionId) }.map { it.facts.key to it.position })
            assertEquals(listOf(null to null, "42.5" to "A", "42.5" to "B", null to null, null to null), db.read { it.chapters(detailed.editionId) }.map { it.number to it.translation })
        }
    }

    @Test
    fun positionsCanBeSwappedWithoutLosingAnID() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh() }
        val swap = "UPDATE imported_chapter SET position = CASE position WHEN 0 THEN 1 ELSE 0 END WHERE edition_id = (SELECT edition_id FROM imported_chapter WHERE position = 3) AND position IN (0, 1)"
        val edition = withLibrary(path) { db -> db.read { it.imported().first().editionId } }
        val before = withLibrary(path) { db -> db.read { it.imports.chapters(edition) } }

        withRawConnection(path) { connection ->
            assertFailsWith<SQLiteException> { connection.execSQL(swap) }
            connection.execSQL("UPDATE imported_chapter SET position = position + 5 WHERE edition_id = '${edition.value}'")
            before.map { it.chapterId.value }.let { listOf(it[1], it[0], it[2], it[3], it[4]) }.forEachIndexed { position, id ->
                connection.execSQL("UPDATE imported_chapter SET position = $position WHERE chapter_id = '$id'")
            }
        }

        val after = withLibrary(path) { db -> db.read { it.imports.chapters(edition) } }
        assertEquals(listOf(before[1], before[0], before[2], before[3], before[4]).map { it.chapterId }, after.map { it.chapterId })
    }

    @Test
    fun nothingIsMadeUpBesideTheFacts() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            assertEquals(emptyList(), db.read { it.readingHistory(10) })
        }

        val untouched = listOf(
            "reading_progress", "reading_history", "chapter_completion", "manifest_revision", "page", "local_file_binding", "source_instance",
            "remote_edition", "remote_chapter", "saved_search", "source_repository",
        )
        withRawConnection(path) { connection -> for (table in untouched) assertEquals(0, connection.long("SELECT count(*) FROM $table"), table) }
        withLibrary(path) { db ->
            db.read { reader ->
                val bookmarked = reader.imported().flatMap { title -> reader.imports.chapters(title.editionId) }.filter { reader.isBookmarked(it.chapterId) }
                assertEquals(listOf("/2a", "/1"), bookmarked.map { it.facts.key })
                assertTrue(reader.series().flatMap { reader.editions(it.id) }.none { it.favorite })
            }
        }
    }

    @Test
    fun theSameAttemptIsAppliedOnce() = libraryTest { path ->
        val first = withLibrary(path) { it.restoreFresh() }
        val stored = libraryRows(path)

        withLibrary(path) { db -> assertEquals(first, db.write { it.imports.restoreFresh(attempt(), restore(), ImportFixture.at + kotlin.time.Duration.parse("1h")) }) }

        assertEquals(stored, libraryRows(path))
    }

    @Test
    fun aRetryGetsItsReceiptWithoutReadingTheImportAgain() = libraryTest { path ->
        val gone = object : Map<ImportRecord, Map<ImportOutcome, Int>> by ImportFixture.counts {
            override val entries get() = error("The preview was closed.")
        }
        val retry = FreshRestore(emptyMap(), emptyList(), sequence { error("The preview was closed.") }, gone)
        withLibrary(path) { db ->
            val receipt = db.restoreFresh()

            assertEquals(receipt, db.restoreFresh(restore = retry))
            assertFailsWith<ImportAttemptMismatchException> { db.restoreFresh(attempt(adapterVersion = 2), retry) }
        }
    }

    @Test
    fun whatTheFileSaidOutlivesAChangeOfWhatIsShown() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            suspend fun facts() = db.read { reader -> reader.imported().map { title -> title.facts to reader.imports.chapters(title.editionId) } }
            val stored = facts()

            // As a refresh of a linked source does.
            rawExecute(path, "UPDATE series SET title = 'Other'", "UPDATE chapter SET number = '9', translation = 'Other'")

            assertEquals(List(5) { "Other" }, db.read { reader -> reader.chapters(reader.imported().first().editionId) }.map { it.translation })
            assertEquals(stored, facts())
            assertEquals(listOf(null, "A", "B", "", null), stored.first().second.map { it.facts.translation })
        }
    }

    @Test
    fun anAttemptThatDiffersInAnyPartCannotUseTheReceipt() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh(attempt(groups = setOf(ImportGroup.Titles)), restore(titles = listOf(title("/a")), counts = storedCounts(ImportRecord.Title to 1), categories = emptyList())) }
        val stored = libraryRows(path)
        val titles = setOf(ImportGroup.Titles)
        val others = mapOf(
            "collection" to attempt(groups = titles, collection = ImportCollectionId("library-2")),
            "bytes" to attempt(groups = titles, sha256 = "b".repeat(64)),
            "adapter" to attempt(groups = titles, adapterVersion = 2),
            "app" to attempt(groups = titles, app = "komikku"),
            // It would store the same rows, because the file has no history.
            "empty group" to attempt(groups = titles + ImportGroup.History),
        )
        withLibrary(path) { db ->
            for ((case, other) in others) assertFailsWith<ImportAttemptMismatchException>(case) { db.restoreFresh(other) }
        }
        assertEquals(stored, libraryRows(path))
    }

    @Test
    fun groupsThatStoredNothingAreStillOnTheReceipt() = libraryTest { path ->
        val attempt = attempt(app = "mihon", groups = setOf(ImportGroup.Categories, ImportGroup.History, ImportGroup.SavedSearches))
        withLibrary(path) { it.restoreFresh(attempt, restore(titles = emptyList(), categories = listOf(ImportFixture.unused), counts = storedCounts(ImportRecord.Category to 1))) }

        withLibrary(path) { db -> assertEquals(attempt, db.read { it.imports.receipts().single().attempt }) }
    }

    @Test
    fun onlyAnEmptyLibraryTakesAnImport() = libraryTest { seed ->
        val directory = seed.removeSuffix("library.db")
        val contents = mapOf<String, (LibraryWriter) -> Unit>(
            "a title" to { it.importEdition(SyntheticSeed.standard) },
            "a removed title" to { it.removeEdition(it.importEdition(SyntheticSeed.standard).editionId, ImportFixture.at) },
            "a category" to { it.createCategory("Empty") },
            "an earlier import" to { it.imports.restoreFresh(attempt("earlier"), restore(), ImportFixture.at) },
        )
        contents.entries.forEachIndexed { index, (case, fill) ->
            val path = "${directory}case-$index.db"
            withLibrary(path) { db ->
                assertTrue(db.read { it.imports.isFresh() }, case)
                db.write(fill)
                assertFalse(db.read { it.imports.isFresh() }, case)
            }
            val before = libraryRows(path)
            withLibrary(path) { db -> assertFailsWith<LibraryNotEmptyException>(case) { db.restoreFresh(attempt("later")) } }
            assertEquals(before, libraryRows(path), case)
        }
    }

    @Test
    fun anImportWhoseLastCategoryIsGoneStillCountsAsContent() = libraryTest { path ->
        withLibrary(path) { db ->
            val receipt = db.restoreFresh(restore = restore(emptyList(), storedCounts(ImportRecord.Category to 1), listOf(ImportFixture.hidden)))
            db.write { writer -> writer.deleteCategory(writer.categories().single().id) }

            assertFailsWith<LibraryNotEmptyException> { db.restoreFresh(attempt("later")) }
            assertEquals(receipt, db.restoreFresh())
        }
    }

    @Test
    fun whatWasConfirmedCannotChangeWhileTheTitlesAreRead() = libraryTest { path ->
        val chosen = ImportGroup.entries.toMutableSet()
        val titles = mutableMapOf(Stored to 2)
        val counts = mutableMapOf(ImportRecord.Title to titles)
        fun restore(yielded: Int) = FreshRestore(emptyMap(), emptyList(), sequence {
            repeat(yielded) { yield(title("/$it")) }
            titles[Stored] = 1
            counts[ImportRecord.Tracker] = mutableMapOf(ImportOutcome.Unsupported to 9)
            chosen.clear()
        }, counts)
        withLibrary(path) { db ->
            assertFailsWith<IllegalStateException> { db.restoreFresh(attempt(groups = chosen), restore(yielded = 1)) }
            assertTrue(db.read { it.imports.isFresh() })

            titles[Stored] = 2
            counts -= ImportRecord.Tracker
            chosen += ImportGroup.entries
            val receipt = db.restoreFresh(attempt(groups = chosen), restore(yielded = 2))
            assertEquals(ImportReceipt(attempt(), ImportFixture.at, storedCounts(ImportRecord.Title to 2)), receipt)
        }
    }

    @Test
    fun textAddedToAListAfterItWasCheckedIsRefused() = libraryTest { path ->
        for (change in listOf<(MutableList<String>) -> ImportedTitleFacts>({ ImportedTitleFacts("7", "/a", genres = it) }, { ImportedTitleFacts("7", "/a", excludedTranslators = it) })) {
            val texts = mutableListOf("ok")
            val facts = change(texts)
            texts += "a\u0000b"
            val late = TitleRestore(facts, "A", added = true, mustStayHidden = false, emptySet(), emptyList())
            withLibrary(path) { db ->
                assertFailsWith<IllegalArgumentException> { db.restoreFresh(restore = restore(listOf(late), storedCounts(ImportRecord.Title to 1), emptyList())) }
                assertTrue(db.read { it.imports.isFresh() })
            }
        }
    }

    @Test
    fun repositoriesAndExtensionsDoNotCountAsContentAndStay() = libraryTest { path ->
        withLibrary(path) { db -> db.write { it.catalog.addRepository("https://one.example/index.pb") } }
        rawExecute(
            path,
            "INSERT INTO extension_version VALUES ('app.one', 'active', (SELECT id FROM source_repository), '${"a".repeat(64)}', 20, '${"b".repeat(64)}')",
            "INSERT INTO extension_version VALUES ('app.one', 'last_good', NULL, '${"a".repeat(64)}', 19, '${"c".repeat(64)}')",
            "INSERT INTO extension_probe VALUES ('app.one', (SELECT id FROM source_repository), '${"a".repeat(64)}', 21, '${"d".repeat(64)}')",
        )
        fun kept() = withRawConnection(path) { connection ->
            listOf("source_repository", "extension_version", "extension_probe").map { connection.rows("SELECT * FROM $it ORDER BY rowid") }
        }
        val before = kept()
        assertTrue(before.all { it.isNotEmpty() })

        withLibrary(path) { db ->
            assertTrue(db.read { it.imports.isFresh() })
            db.restoreFresh()
        }

        assertEquals(before, kept())
    }

    @Test
    fun deviceSettingsDoNotCountAsContentAndStay() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write {
                it.settings[DeviceSetting.UnmeteredOnly] = false
                it.settings[DeviceSetting.DownloadsPaused] = true
            }
            assertTrue(db.read { it.imports.isFresh() })

            db.restoreFresh()

            assertEquals(false, db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertEquals(true, db.read { it.settings[DeviceSetting.DownloadsPaused] })
        }
    }

    @Test
    fun refreshRunsAndSettingsDoNotCountAsContentAndStay() = libraryTest { path ->
        withLibrary(path) { db ->
            val finished = db.write {
                it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Weekly
                it.settings[DeviceSetting.RefreshUnmeteredOnly] = false
                it.settings[DeviceSetting.RefreshBatteryNotLow] = false
                val run = it.refresh.beginRun(RefreshTrigger.Scheduled, ImportFixture.at).id
                it.refresh.finishRun(run, ImportFixture.at)
                run
            }
            val unfinished = db.write { it.refresh.beginRun(RefreshTrigger.Manual, ImportFixture.at) }
            assertTrue(db.read { it.imports.isFresh() })

            db.restoreFresh()

            assertEquals(RefreshInterval.Weekly, db.read { it.settings[DeviceSetting.RefreshSchedule] })
            assertEquals(false, db.read { it.settings[DeviceSetting.RefreshUnmeteredOnly] })
            assertEquals(false, db.read { it.settings[DeviceSetting.RefreshBatteryNotLow] })
            assertEquals(finished, db.read { it.refresh.latestFinishedRun() }?.id)
            assertEquals(unfinished, db.read { it.refresh.unfinishedRun() })
        }
    }

    @Test
    fun anImportWithNothingToStoreLeavesNoTrace() = libraryTest { path ->
        val counts = mapOf(ImportRecord.Tracker to mapOf(ImportOutcome.Unsupported to 3))
        withLibrary(path) { db ->
            assertFailsWith<NothingToImportException> { db.restoreFresh(restore = restore(emptyList(), counts, emptyList())) }
            assertTrue(db.read { it.imports.isFresh() && it.imports.receipts().isEmpty() })
        }
        assertEquals(emptyList(), libraryRows(path))
    }

    @Test
    fun anImportThatStoresSomethingElseThanWasConfirmedIsRefused() = libraryTest { path ->
        val stored = ImportFixture.counts.filterValues { Stored in it }.keys
        val wrong = stored.associate { record ->
            "one more of $record" to ImportFixture.counts + (record to ImportFixture.counts.getValue(record) + (Stored to ImportFixture.counts.getValue(record).getValue(Stored) + 1))
        } + stored.associate { record -> "$record not counted" to ImportFixture.counts - record } +
            ("a record without a writer" to ImportFixture.counts + (ImportRecord.Tracker to mapOf(Stored to 1)))
        withLibrary(path) { db ->
            for ((case, counts) in wrong) assertFailsWith<IllegalStateException>(case) { db.restoreFresh(restore = restore(counts = counts)) }
        }
        assertEquals(emptyList(), libraryRows(path))
    }

    private suspend fun restoreWithSearches(): FreshRestore {
        val rows = admitted { generatedSearch(); generatedSearch(0) }
        val base = restore()
        val counts = base.counts + (ImportRecord.SavedSearch to mapOf(Stored to rows.size))
        return FreshRestore(base.sourceLabels, base.categories, base.titles, counts, searches = rows)
    }

    @Test
    fun recordsOfAGroupThatWasNotChosenAreRefused() = libraryTest { path ->
        withLibrary(path) { db ->
            for (group in ImportGroup.entries) {
                assertFailsWith<IllegalArgumentException>(group.name) { db.restoreFresh(attempt(groups = ImportGroup.entries.toSet() - group), restoreWithSearches()) }
            }
        }
        assertEquals(emptyList(), libraryRows(path))
    }

    @Test
    fun aHiddenTitleWithoutAHiddenCategoryStopsTheWholeImport() = libraryTest { path ->
        val counts = storedCounts(ImportRecord.Title to 2, ImportRecord.Category to 3, ImportRecord.Assignment to 1)
        withLibrary(path) { db ->
            val failure = assertFailsWith<IllegalStateException> {
                db.restoreFresh(restore = restore(listOf(title("/a"), title("/secret", mustStayHidden = true, categories = setOf(0))), counts))
            }
            assertFalse("secret" in failure.message.orEmpty())
        }
        assertEquals(emptyList(), libraryRows(path))
    }

    @Test
    fun categoriesTheLibraryCannotTellApartStopTheImportWithoutNamingThem() = libraryTest { path ->
        val twice = listOf(ImportFixture.hidden, ImportFixture.hidden.copy(name = " PRIVATE "))
        withLibrary(path) { db ->
            val failure = assertFailsWith<IllegalStateException> { db.restoreFresh(restore = restore(emptyList(), storedCounts(ImportRecord.Category to 2), twice)) }
            assertFalse("private" in failure.stackTraceToString().lowercase())
        }
        assertEquals(emptyList(), libraryRows(path))
    }

    @Test
    fun keysAndTextTheLibraryCannotKeepAreRefusedBeforeAWrite() {
        for (bad in listOf("", "  ", "\u0000", "a\u0000b", "a\uD83D", "\uDCD6b")) {
            assertFailsWith<IllegalArgumentException> { ImportedTitleFacts(bad, "/a") }
            assertFailsWith<IllegalArgumentException> { ImportedTitleFacts("7", bad) }
            assertFailsWith<IllegalArgumentException> { ImportedChapterFacts(bad) }
            assertFailsWith<IllegalArgumentException> { ImportedCategoryFacts(bad, null, null, null, null) }
            assertFailsWith<IllegalArgumentException> { ImportCollectionId(bad) }
            assertFailsWith<IllegalArgumentException> { ImportAttemptId(bad) }
        }
        assertFailsWith<IllegalArgumentException> { ImportedTitleFacts("7", "/a", notes = "a\u0000b") }
        assertFailsWith<IllegalArgumentException> { ImportedTitleFacts("7", "/a", genres = listOf("ok", "\u0000")) }
        assertFailsWith<IllegalArgumentException> { ImportedChapterFacts("/1", name = "a\u0000b") }
        assertFailsWith<IllegalArgumentException> { ImportedChapterFacts("/1", translation = "a\u0000b") }
        assertFailsWith<IllegalArgumentException> { ChapterRestore(ImportedChapterFacts("/1"), null, shownTranslation = "a\u0000b") }
        assertFailsWith<IllegalArgumentException> { TitleRestore(ImportedTitleFacts("7", "/a", isInLibrary = false), "A", added = true, false, emptySet(), emptyList()) }
    }

    @Test
    fun everyCodeFitsTheSchema() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh() }
        withRawConnection(path) { connection ->
            connection.execSQL("DELETE FROM import_receipt_count")
            for (record in ImportRecord.entries) for (outcome in ImportOutcome.entries) {
                connection.execSQL("INSERT INTO import_receipt_count VALUES ('attempt-1', '${record.code}', '${outcome.code}', 1)")
            }
        }
        val every = ImportRecord.entries.associateWith { ImportOutcome.entries.associateWith { 1 } }
        withLibrary(path) { db -> assertEquals(every, db.read { it.imports.receipts().single().counts }) }
    }

    @Test
    fun aTitleOutsideTheLibraryStaysThereWhateverIsAsked() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            val edition = db.hiddenNonmember().editionId
            val (open, private) = db.read { reader -> listOf("Reading", "Private").map { name -> reader.categories().single { it.name == name }.id } }
            val stored = libraryRows(path)
            val actions = mapOf<String, (LibraryWriter) -> Unit>(
                "favorite" to { it.setFavorite(edition, true) },
                "remove" to { it.removeEdition(edition, ImportFixture.at) },
                "restore" to { it.restoreEdition(edition) },
                "join a category" to { it.setCategoryMembership(edition, open, true) },
                "leave a category" to { it.setCategoryMembership(edition, private, false) },
            )
            for ((case, action) in actions) assertFailsWith<LibraryStaleStateException>(case) { db.write(action) }
            assertEquals(stored, libraryRows(path))
            assertEquals(false, db.read { it.edition(edition) }?.added)
            assertEquals(listOf(true, false, true, true), db.read { reader -> reader.series().map { reader.editions(it.id).single().added } })
            assertEquals(listOf("7", "8"), db.read { reader -> reader.remote.editionsTitled("same TITLE").map { reader.imports.title(it)!!.facts.sourceKey } })
        }
    }

    @Test
    fun aFileOrSourceOfTheSameTitleNeverBringsANonmemberIn() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            val edition = db.hiddenNonmember().editionId
            val imported = db.write { it.importEdition(LocalEditionImport("Same title", null, "local/Same title", SyntheticSeed.standard.chapters, SourceReference("0", "/same"))) }
            assertNotEquals(edition, imported.editionId)
            assertEquals(false, db.read { it.edition(edition) }?.added)

            // Both origins have to allow it, so a link to a source in the library doesn't add the title.
            rawExecute(
                path,
                "INSERT INTO source_repository (id, address) VALUES ('r1', 'https://one.example/index.pb')",
                "INSERT INTO source_instance (id, package_name, source_id, server, profile_id, repository_id, repository_address, signer, name, language, profile_name, enabled, connection) " +
                    "VALUES ('i1', 'app.one', 7, NULL, 'default', 'r1', 'https://one.example/index.pb', '${"ab".repeat(32)}', NULL, '', NULL, 1, 1)",
                "INSERT INTO remote_edition VALUES ('${edition.value}', 'i1', '/same', NULL, 0, 0, 1)",
            )
            assertEquals(false, db.read { it.edition(edition) }?.added)
            assertFailsWith<LibraryStaleStateException> { db.write { it.setFavorite(edition, true) } }
            assertFalse(edition in db.read { it.remote.editionsTitled("Same title") })
        }
    }

    @Test
    fun aMemberCanBeOrganizedRemovedAndRestored() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            val edition = db.title("/same", "7").editionId
            val category = db.read { it.categories().first().id }
            assertFalse(category in db.read { it.categoriesOf(edition) })
            db.write {
                it.setFavorite(edition, true)
                it.setCategoryMembership(edition, category, true)
            }
            assertTrue(category in db.read { it.categoriesOf(edition) })
            db.write { it.removeEdition(edition, ImportFixture.at) }
            assertEquals(ImportFixture.at, db.read { it.edition(edition) }?.removedAt)
            assertFalse(edition in db.read { it.remote.editionsTitled("Same title") })
            db.write { it.restoreEdition(edition) }
            assertEquals(EditionRecord(edition, db.read { it.edition(edition)!!.seriesId }, null, favorite = true), db.read { it.edition(edition) })
            assertEquals(true, db.title("/same", "7").added)
            assertTrue(category in db.read { it.categoriesOf(edition) })
        }
    }

    @Test
    fun categoriesKeepTheirOrderAndWhatTheFileSaidWhateverBecomesOfThem() = libraryTest { path ->
        fun baseline() = withRawConnection(path) { connection ->
            connection.rows("SELECT id, name, source_order, source_category_id, flags, hidden FROM imported_category ORDER BY rowid") + connection.rows("SELECT * FROM imported_edition_category ORDER BY 2, 3")
        }
        fun links() = withRawConnection(path) { it.rows("SELECT i.name, c.name FROM imported_category i LEFT JOIN category c ON c.id = i.category_id ORDER BY i.rowid") }
        withLibrary(path) { db ->
            db.restoreFresh()
            // A missing order counts as 0.
            assertEquals(listOf("Unused" to false, "Private" to true, "Reading" to false), db.read { reader -> reader.categories().map { it.name to it.hidden } })
            val (unused, private, reading) = db.read { reader -> reader.categories().map { it.id } }
            val hidden = db.hiddenNonmember().editionId
            assertEquals(listOf(private, reading), db.read { it.categoriesOf(hidden) })
            val before = baseline()
            assertEquals(listOf("Unused|Unused", "Private|Private", " Reading |Reading"), links())

            db.write {
                it.renameCategory(private, "Shown")
                it.setCategoryHidden(private, false)
                it.deleteCategory(reading)
                it.deleteCategory(unused)
                it.createCategory("Reading")
                it.createCategory("Private")
            }

            assertEquals(before, baseline())
            assertEquals(listOf("Unused|NULL", "Private|Shown", " Reading |NULL"), links())
            assertEquals(listOf(private), db.read { it.categoriesOf(hidden) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun discardingAClaimKeepsTheBookmarkAndTheDateAndCannotBeUndone() = libraryTest { path ->
        val chapter = withLibrary(path) { db ->
            val history = ImportedHistoryFacts(5, 6)
            db.restoreFresh(
                restore = restore(
                    listOf(title("/a", chapters = listOf(chapter("/1", reading = ImportedReadingFacts(isRead = true, isBookmarked = true, lastPage = 3), history = history)))),
                    storedCounts(ImportRecord.Title to 1, ImportRecord.Chapter to 1, ImportRecord.Reading to 1, ImportRecord.History to 1), emptyList(),
                ),
            )
            val stored = db.read { it.imports.chapters(it.imported().single().editionId).single() }
            assertTrue(stored.hasActiveClaim)
            assertFailsWith<ReadingStateResetException> { db.write { it.imports.discardReading(stored.chapterId, 1) } }
            assertEquals(ReadingProgress(stored.chapterId, 1, null, null, null), db.write { it.imports.discardReading(stored.chapterId, 0) })
            stored
        }
        val rows = libraryRows(path)
        withLibrary(path) { db ->
            assertEquals(chapter.copy(hasActiveClaim = false), db.read { it.imports.chapters(it.imported().single().editionId).single() })
            assertTrue(db.read { it.isBookmarked(chapter.chapterId) })
            assertFailsWith<ReadingStateResetException> { db.write { it.imports.discardReading(chapter.chapterId, 0) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.imports.discardReading(chapter.chapterId, 1) } }
        }
        assertEquals(rows, libraryRows(path))
    }

    @Test
    fun onlyAClaimWithoutPagesCanBeDiscarded() = libraryTest { path ->
        withLibrary(path) { db ->
            db.restoreFresh()
            val chapters = db.read { reader -> reader.imports.chapters(reader.imported().first().editionId) }.associateBy { it.facts.key }
            assertEquals(mapOf("/1" to false, "/2a" to true, "/2b" to true, "/3" to false, "/4" to false), chapters.mapValues { it.value.hasActiveClaim })
            val local = db.write { it.importEdition(SyntheticSeed.standard) }.chapters.first().chapterId
            val bookmarkOnly = db.read { it.imports.chapters(db.let { _ -> it.imported().single { title -> !title.added }.editionId }).single().chapterId }
            for (chapter in listOf(chapters.getValue("/1").chapterId, chapters.getValue("/3").chapterId, bookmarkOnly, local, ChapterId("none"))) {
                assertFailsWith<LibraryStaleStateException> { db.write { it.imports.discardReading(chapter, 0) } }
            }

            val claimed = chapters.getValue("/2a").chapterId
            rawExecute(path, "INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('rev', '${claimed.value}', 1)")
            assertFailsWith<LibraryStaleStateException> { db.write { it.imports.discardReading(claimed, 0) } }
            db.write { it.resetReading(claimed, 0) }
            assertFalse(db.read { reader -> reader.imports.chapters(reader.imported().first().editionId).single { it.chapterId == claimed }.hasActiveClaim })
        }
    }

    @Test
    fun aFailureAtAnyTableLeavesNothingAndTheAttemptCanBeMadeAgain() = libraryTest { path ->
        withLibrary(path) {}
        val restore = restoreWithSearches()
        val tables = listOf(
            "import_collection", "category", "imported_category", "imported_source", "series", "edition", "imported_edition", "imported_edition_text",
            "edition_category", "imported_edition_category", "chapter", "imported_chapter", "chapter_bookmark", "imported_saved_search", "import_receipt", "import_receipt_group", "import_receipt_count", "import_commit",
        )
        for (table in tables) {
            // Lets the first row pass where there are several, so that some rows of the table are written.
            rawExecute(path, "CREATE TRIGGER refuse BEFORE INSERT ON $table WHEN (SELECT count(*) FROM $table) >= ${if (table in setOf("import_collection", "import_receipt", "import_commit", "imported_edition_text")) 0 else 1} BEGIN SELECT RAISE(ABORT, 'refused'); END")
            withLibrary(path) { db ->
                assertFailsWith<SQLiteException>(table) { db.restoreFresh(restore = restore) }
                // Catching the failure inside the write doesn't save what was written before it.
                assertFailsWith<SQLiteException>(table) { db.write { runCatching { it.imports.restoreFresh(attempt(), restore, ImportFixture.at) } } }
                assertNull(db.read { it.imports.receipt(attempt().id) }, table)
            }
            assertEquals(emptyList(), libraryRows(path), table)
            rawExecute(path, "DROP TRIGGER refuse")
        }
        withLibrary(path) { db -> assertEquals(restore.counts, db.restoreFresh(restore = restore).counts) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aFullDiskLeavesTheLibraryEmptyAndUsable() = libraryTest { path ->
        lateinit var connection: SQLiteConnection
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection = BundledSQLiteDriver().open(fileName).also { connection = it }
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            connection.prepare("PRAGMA max_page_count = ${connection.long("PRAGMA page_count") + 2}").use { it.step() }
            val large = restore(
                listOf(title("/large", chapters = (1..2_000).map { chapter("/$it") })), storedCounts(ImportRecord.Title to 1, ImportRecord.Chapter to 2_000), emptyList(),
            )
            assertTrue("full" in assertFailsWith<SQLiteException> { db.restoreFresh(restore = large) }.message.orEmpty())
            assertTrue(db.read { it.imports.isFresh() })

            connection.prepare("PRAGMA max_page_count = 1000000").use { it.step() }
            assertEquals(2_000, db.restoreFresh(restore = large).counts.getValue(ImportRecord.Chapter).getValue(Stored))
        }
    }

    @Test
    fun equalKeysOfTwoCollectionsStayTwoTitles() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh(restore = restore(listOf(title("/a")), storedCounts(ImportRecord.Title to 1), emptyList())) }
        rawExecute(
            path,
            "INSERT INTO import_collection VALUES ('library-2', 'android')",
            "INSERT INTO imported_source (collection_id, source_key, label) VALUES ('library-2', '7', 'Other')",
            "INSERT INTO series (id, title) VALUES ('s2', 'Same title')",
            "INSERT INTO edition (id, series_id) VALUES ('e2', 's2')",
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) VALUES ('e2', 'library-2', '7', '/a', 1)",
        )

        withLibrary(path) { db ->
            val titles = db.read { it.imported() }
            assertEquals(listOf(ImportFixture.collection, ImportCollectionId("library-2")), titles.map { it.collection })
            assertEquals(listOf(null, "Other"), titles.map { it.sourceLabel })
            assertEquals(2, titles.map { it.editionId }.toSet().size)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aTitleSaysTheCollectionItCameFromAndWhenThatWasFirstImported() = libraryTest { path ->
        withLibrary(path) { it.restoreFresh() }

        withLibrary(path) { db ->
            db.read { reader ->
                val title = reader.imported().first()
                val facts = reader.imports.collectionOf(title.editionId)

                assertEquals(title.collection, facts?.collection)
                // The title the library shows, which a link names once, in the words it was stored with.
                val shown = reader.series().single { series -> reader.editions(series.id).any { it.id == title.editionId } }
                assertEquals(shown.title, facts?.title)
                assertEquals(1, facts?.collectionNumber)
                assertEquals(ImportFixture.at, facts?.firstImported)
                // No link yet, so the collection follows no source.
                assertNull(facts?.follows)
                assertNull(reader.imports.collectionOf(EditionId("missing")))
            }
        }
    }
}
