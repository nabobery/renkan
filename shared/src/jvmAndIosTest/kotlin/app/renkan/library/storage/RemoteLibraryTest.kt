package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.activation.PackageApproval
import app.renkan.activation.RuntimePackage
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceId
import app.renkan.source.FilterChoice
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.SourceQuery
import app.renkan.library.storage.RemoteAddOutcome.Added
import app.renkan.library.storage.RemoteAddOutcome.AlreadyInLibrary
import app.renkan.library.storage.RemoteAddOutcome.Restored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class RemoteLibraryTest {

    private val t0 = Instant.fromEpochSeconds(1_000)
    private val t1 = Instant.fromEpochSeconds(2_000)
    private val key = Sha256("ab".repeat(32))
    private val otherKey = Sha256("cd".repeat(32))
    private val packageName = "app.example.komga"
    private val server = SourceServer.parse("http://library.example:25600")

    /** The exact IDs of three sources of one extension. All three change when read as 64-bit floating point. */
    private val komgaIds = listOf(4508733312114627536, 8074481155021144106, 5132811728275817394).map(::SourceId)

    private fun LibraryWriter.publish(id: RepositoryId, signer: Sha256 = key, name: String = packageName, sources: List<SourceId> = komgaIds, versionCode: Long = 1) {
        val index = CatalogFixtures.store(listOf(extension(name, sources.map { source(it.value) }, versionCode = versionCode)), signingKey = signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(id), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, t0)
    }

    private fun LibraryWriter.approve(id: RepositoryId, signer: Sha256 = key, versionCode: Long = 1): SourceOrigin {
        val version = PackageApproval(id, packageName, signer, versionCode, Sha256(versionCode.toString().padStart(64, '0')), PackageFormat.Apk)
        activation.startProbe(version, checkNotNull(catalog.repository(id)).snapshot)
        activation.activate(version)
        return SourceOrigin(id, signer)
    }

    /** Adds a repository that lists the extension and approves the extension from it. */
    private fun LibraryWriter.origin(address: String = "https://one.example/index.pb", signer: Sha256 = key): SourceOrigin {
        val id = catalog.addRepository(address)
        publish(id, signer)
        return approve(id, signer)
    }

    /** Approves version [versionCode] of the Runtime, adding its repository the first time. */
    private fun LibraryWriter.runtime(versionCode: Long = 1): RepositoryId {
        val address = "https://runtime.example/index.pb"
        val id = catalog.repositories().firstOrNull { it.address == address }?.id ?: catalog.addRepository(address).also { added ->
            publish(added, otherKey, RuntimePackage.NAME, listOf(SourceId(1)))
        }
        val version = PackageApproval(id, RuntimePackage.NAME, otherKey, versionCode, Sha256("f$versionCode".padStart(64, '0')), PackageFormat.Apk)
        activation.startProbe(version, checkNotNull(catalog.repository(id)).snapshot)
        activation.activate(version)
        return id
    }

    private fun LibraryReader.active(name: String): PackageApproval = checkNotNull(activation.record(name).active)

    private fun configuration(sourceId: SourceId = komgaIds[0], profile: SourceProfileId = SourceProfileId.Default) =
        SourceConfiguration(packageName, sourceId, server, profile)

    private fun listing(vararg chapters: RemoteChapterListing, title: String = "Seed", seriesKey: String = "/seed/series") =
        RemoteEditionListing(seriesKey, title, chapters.toList())

    private val chapter42A = RemoteChapterListing("/seed/42a", "Ch. 42", "42", "A")
    private val chapter42B = RemoteChapterListing("/seed/42b", "Ch. 42", "42", "B")
    private val chapter42Extra = RemoteChapterListing("/seed/42.5", "Ch. 42.5 Extra", "42.5")
    private val standard = listing(chapter42A, chapter42B, chapter42Extra)

    private suspend fun LibraryDatabase.addSource(): SourceInstanceId =
        write { writer -> writer.remote.addSource(configuration(), writer.origin(), SourceLabels("Komga", "all")) }

    private suspend fun LibraryDatabase.add(source: SourceInstanceId, listing: RemoteEditionListing = standard): RemoteAddResult {
        val ticket = read { it.remote.sourceTicket(source) }
        return write { it.remote.addEdition(ticket, listing, t0) }
    }

    private suspend fun LibraryDatabase.refresh(edition: EditionId, listing: RemoteEditionListing) {
        val ticket = write { it.remote.beginRefresh(edition) }
        write { it.remote.refreshEdition(ticket, listing, t1) }
    }

    private suspend fun LibraryDatabase.chapterId(edition: EditionId, key: String): ChapterId =
        read { reader -> reader.remote.remoteChapters(edition).single { it.key == key }.chapterId }

    /** Every row of every remote, imported and library table, to show that a refused write stored nothing. */
    private fun rows(path: String): List<String> = withRawConnection(path) { connection ->
        listOf(
            "source_instance", "remote_edition", "remote_chapter", "import_collection", "imported_source", "imported_edition",
            "series", "edition", "chapter", "manifest_revision", "page", "local_file_binding", "reading_progress",
            "chapter_completion", "chapter_bookmark", "reading_history",
        ).flatMap { table -> connection.rows("SELECT * FROM $table ORDER BY rowid").map { "$table $it" } }
    }

    /** Makes [edition] one that came from a backup, with [added] as the file's word about the library. */
    private fun importOrigin(path: String, edition: EditionId, added: Boolean = true) = withRawConnection(path) { connection ->
        connection.execSQL("INSERT INTO import_collection (id, format) VALUES ('c', 'android')")
        connection.execSQL("INSERT INTO imported_source (collection_id, source_key) VALUES ('c', '7')")
        connection.execSQL(
            "INSERT INTO imported_edition (edition_id, collection_id, source_key, series_key, added) " +
                "VALUES ('${edition.value}', 'c', '7', '/backup/${edition.value}', ${if (added) 1 else 0})",
        )
    }

    /** What the source and the import say about the library, and whether anything removed the title. */
    private fun membership(path: String, edition: EditionId, source: Boolean, imported: Boolean, removedAt: Long? = null) =
        withRawConnection(path) { connection ->
            connection.execSQL("UPDATE remote_edition SET added = ${if (source) 1 else 0} WHERE edition_id = '${edition.value}'")
            connection.execSQL("UPDATE imported_edition SET added = ${if (imported) 1 else 0} WHERE edition_id = '${edition.value}'")
            connection.execSQL("UPDATE edition SET removed_at = ${removedAt ?: "NULL"} WHERE id = '${edition.value}'")
        }

    /** Gives [chapter] the pages a later reader would, since only a chapter with pages has reading progress. */
    private fun resolve(path: String, chapter: ChapterId) = withRawConnection(path) { connection ->
        connection.execSQL("INSERT INTO manifest_revision (id, chapter_id, revision) VALUES ('r-${chapter.value}', '${chapter.value}', 1)")
        connection.execSQL("INSERT INTO page (id, manifest_revision_id, ordinal, entry_name) VALUES ('p-${chapter.value}', 'r-${chapter.value}', 0, '1')")
    }

    private fun positionIn(chapter: ChapterId) = ReadingPositionUpdate(
        chapter, 0, ManifestRevisionId("r-${chapter.value}"),
        ReadingPosition(PageAnchor(PageId("p-${chapter.value}"), 0.5), ReadingMode.SinglePage, ReadingDirection.RightToLeft),
        completed = true, readAt = t1,
    )

    @Test
    fun threeSourcesOfOneExtensionWithTheSamePathsKeepSeparateChaptersAndMarks() = libraryTest { path ->
        val editions = withLibrary(path) { db ->
            val sources = db.write { writer ->
                val origin = writer.origin()
                komgaIds.map { writer.remote.addSource(configuration(it), origin, SourceLabels()) }
            }
            sources.map { db.add(it).editionId }
        }
        val chapters = withLibrary(path) { db -> editions.map { db.chapterId(it, "/seed/42a") } }
        assertEquals(3, chapters.toSet().size)
        chapters.forEach { resolve(path, it) }

        withLibrary(path) { db ->
            db.write { it.saveReadingPosition(positionIn(chapters[0])) }
            db.write { it.setBookmark(chapters[1], true) }
        }

        withLibrary(path) { db ->
            editions.forEach { db.refresh(it, standard) }
            db.read { reader ->
                assertEquals(komgaIds, reader.remote.sources().map { it.configuration.sourceId })
                assertEquals(listOf("4508733312114627536", "8074481155021144106", "5132811728275817394"), reader.remote.sources().map { it.displayName })
                assertEquals(3, reader.series().size)
                assertEquals(listOf(null, null, null), reader.series().map { it.source })
                assertEquals(listOf(true, false, false), chapters.map { reader.readingProgress(it).completed })
                assertEquals(listOf(false, true, false), chapters.map { reader.isBookmarked(it) })
                assertEquals(listOf(ReadingHistoryEntry(chapters[0], t1)), reader.readingHistory(10))
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun twoProfilesOnOneServerAreTwoLibraries() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            val second = configuration(profile = SourceProfileId.random())
            val sources = db.write { writer ->
                listOf(configuration(), second).map { writer.remote.addSource(it, origin, SourceLabels("Komga")) }
            }
            val added = sources.map { db.add(it) }

            assertEquals(listOf(Added, Added), added.map { it.outcome })
            assertNotEquals(added[0].editionId, added[1].editionId)
            assertNotEquals(added[0].seriesId, added[1].seriesId)
            val repeated = assertFailsWith<SourceInstanceExistsException> { db.write { it.remote.addSource(second, origin, SourceLabels("Again")) } }
            assertEquals(sources[1], repeated.existing)
            assertEquals(second, db.read { it.remote.source(sources[1]) }?.configuration)
        }
    }

    @Test
    fun addedEditionHasItsChaptersInSourceOrderWithoutPagesOrFiles() = libraryTest { path ->
        val edition = withLibrary(path) { db -> db.add(db.addSource()).editionId }

        withLibrary(path) { db ->
            db.read { reader ->
                val chapters = reader.remote.remoteChapters(edition)
                assertEquals(listOf("/seed/42a", "/seed/42b", "/seed/42.5"), chapters.map { it.key })
                assertEquals(listOf(0, 1, 2), chapters.map { it.position })
                assertEquals(listOf("42" to "A", "42" to "B", "42.5" to null), reader.chapters(edition).map { it.number to it.translation })
                for (chapter in chapters) {
                    assertEquals(emptyList(), reader.manifestRevisions(chapter.chapterId))
                    assertEquals(null, reader.chapterBinding(chapter.chapterId))
                }
                assertEquals(emptyList(), reader.localFileBindings())
                assertEquals("/seed/series", reader.remote.remoteEdition(edition)?.seriesKey)
            }
        }
    }

    @Test
    fun groupsOfAChapterAreKeptOneByOneWithoutNamingIt() = libraryTest { path ->
        val two = chapter42A.copy(translation = "A, Inc, B", groups = listOf("A, Inc", "B"))
        val edition = withLibrary(path) { db -> db.add(db.addSource(), listing(two, chapter42B, chapter42Extra)).editionId }
        val id = withLibrary(path) { db ->
            db.read { reader ->
                val chapters = reader.remote.remoteChapters(edition)
                assertEquals(listOf(listOf("A, Inc", "B"), listOf("B"), emptyList()), chapters.map { it.groups })
                assertEquals(listOf("42", "42", "42.5"), chapters.map { it.number })
                chapters[0].chapterId
            }
        }
        withLibrary(path) { db ->
            db.refresh(edition, listing(two.copy(translation = "C", groups = listOf("C")), chapter42B, chapter42Extra))
            assertEquals(id to listOf("C"), db.read { it.remote.remoteChapters(edition) }.first().let { it.chapterId to it.groups })
        }
        assertFailsWith<IllegalArgumentException> { chapter42A.copy(groups = listOf(" ")) }
        assertFailsWith<RepeatedChapterKeyException> { listing(chapter42A, chapter42A.copy(groups = listOf("C"))) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun savedSearchesBelongToOneSourceAndComeBackAsChosen() = libraryTest { path ->
        val query = SourceQuery.Search(
            " seed, 連環 ",
            listOf(
                FilterChoice(listOf(FilterStep("Type")), FilterValue.Option(FilterStep("Books"))),
                FilterChoice(listOf(FilterStep("Genres"), FilterStep("Drama", 2, 3)), FilterValue.Toggle(false)),
                FilterChoice(listOf(FilterStep("Year")), FilterValue.Text("")),
                FilterChoice(listOf(FilterStep("Genres"), FilterStep("More"), FilterStep("")), FilterValue.Include(IncludeRule.Exclude)),
                FilterChoice(listOf(FilterStep("Order")), FilterValue.Sort(FilterStep("Name"), ascending = false)),
            ),
        )
        val (first, second) = withLibrary(path) { db ->
            db.write { writer ->
                val origin = writer.origin()
                val sources = listOf(configuration(), configuration(profile = SourceProfileId.random())).map { writer.remote.addSource(it, origin, SourceLabels()) }
                writer.remote.saveSearch(sources[0], "Mine", query)
                writer.remote.saveSearch(sources[0], "Other", SourceQuery.Search("x"))
                writer.remote.saveSearch(sources[1], "Mine", SourceQuery.Search("second"))
                sources[0] to sources[1]
            }
        }
        withLibrary(path) { db ->
            val saved = db.read { it.remote.savedSearches(first) }
            assertEquals(listOf("Mine" to query, "Other" to SourceQuery.Search("x")), saved.map { it.name to it.query })
            assertEquals(listOf(SourceQuery.Search("second")), db.read { it.remote.savedSearches(second) }.map { it.query })

            val changed = SourceQuery.Search("new", query.filters.take(1))
            assertEquals(saved[0].id, db.write { it.remote.saveSearch(first, "Mine", changed) })
            assertEquals(listOf(changed, SourceQuery.Search("x")), db.read { it.remote.savedSearches(first) }.map { it.query })
            db.write { it.remote.deleteSavedSearch(saved[0].id) }
            assertEquals(listOf("Other"), db.read { it.remote.savedSearches(first) }.map { it.name })
            assertEquals(1, db.read { it.remote.savedSearches(second) }.size)
        }
        withRawConnection(path) { connection -> assertEquals(0, connection.long("SELECT count(*) FROM saved_search_filter_step")) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun editionsOfOneSeriesShareItAndAreTellableApart() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val color = standard.copy(editionKey = "color", editionName = "Color")
            val plain = db.add(source)
            val colored = db.add(source, color)

            assertEquals(plain.seriesId, colored.seriesId)
            assertNotEquals(plain.editionId, colored.editionId)
            assertEquals(AlreadyInLibrary, db.add(source, color).outcome)
            assertEquals(listOf(null, "Color"), db.read { it.editions(plain.seriesId) }.map { it.name })
        }
    }

    @Test
    fun refreshUpdatesLabelsAndOrderAndKeepsEveryIdentityAndMark() = libraryTest { path ->
        val edition = withLibrary(path) { db -> db.add(db.addSource()).editionId }
        val (read, bookmarked) = withLibrary(path) { db -> db.chapterId(edition, "/seed/42a") to db.chapterId(edition, "/seed/42b") }
        resolve(path, read)
        val before = withLibrary(path) { db ->
            db.write { it.saveReadingPosition(positionIn(read)) }
            db.write { it.setBookmark(bookmarked, true) }
            db.read { reader -> reader.remote.remoteChapters(edition).associate { it.key to it.chapterId } to reader.readingProgress(read) }
        }

        withLibrary(path) { db ->
            val new = RemoteChapterListing("/seed/43", "Ch. 43", "43")
            // 42.5 is gone, A is renamed and renumbered, and the rest moved.
            db.refresh(edition, listing(new, chapter42B, chapter42A.copy(name = "Finale", number = "42.1", translation = "A2"), title = "Renamed"))
        }

        withLibrary(path) { db ->
            db.read { reader ->
                val after = reader.remote.remoteChapters(edition)
                assertEquals(listOf("/seed/43", "/seed/42b", "/seed/42a", "/seed/42.5"), after.map { it.key })
                assertEquals(listOf(true, true, true, false), after.map { it.listed })
                assertEquals(before.first, after.filter { it.key != "/seed/43" }.associate { it.key to it.chapterId })
                assertEquals("Finale", after[2].name)
                assertEquals(ChapterRecord(read, edition, "42.1", "A2"), reader.chapters(edition).first())
                assertEquals("Renamed", reader.series().single().title)
                assertEquals(before.second, reader.readingProgress(read))
                assertTrue(reader.isBookmarked(bookmarked))
                assertEquals(listOf(read), reader.readingHistory(10).map { it.chapterId })
                assertEquals(1, reader.manifestRevisions(read).size)
                assertEquals(t1, reader.remote.remoteEdition(edition)?.refreshedAt)
            }
            db.refresh(edition, standard)
            val relisted = db.read { it.remote.remoteChapters(edition) }
            assertEquals(before.first["/seed/42.5"], relisted.single { it.key == "/seed/42.5" && it.listed }.chapterId)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun whetherAChapterIsListedIsReadByItsId() = libraryTest { path ->
        val edition = withLibrary(path) { db -> db.add(db.addSource()).editionId }
        withLibrary(path) { db ->
            val (kept, gone) = db.chapterId(edition, "/seed/42b") to db.chapterId(edition, "/seed/42.5")
            db.refresh(edition, listing(chapter42B, chapter42A))

            db.read { reader ->
                assertEquals(true, reader.remote.isListed(kept), "listed")
                assertEquals(false, reader.remote.isListed(gone), "no longer listed")
                assertNull(reader.remote.isListed(ChapterId("missing")), "unknown")
            }
        }
    }

    @Test
    fun refreshingTheSameListingAddsNoRows() = libraryTest { path ->
        val edition = withLibrary(path) { db -> db.add(db.addSource()).editionId }
        fun counts() = withRawConnection(path) { connection ->
            listOf("series", "edition", "chapter", "remote_edition", "remote_chapter").map { connection.long("SELECT count(*) FROM $it") }
        }
        val before = counts()

        withLibrary(path) { db -> repeat(3) { db.refresh(edition, standard) } }

        assertEquals(before, counts())
    }

    @Test
    fun olderRefreshCannotReplaceANewerOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add(db.addSource()).editionId
            val slow = db.write { it.remote.beginRefresh(edition) }
            val fast = db.write { it.remote.beginRefresh(edition) }
            db.write { it.remote.refreshEdition(fast, listing(chapter42B, title = "Newer"), t1) }
            val before = rows(path)

            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.refreshEdition(slow, listing(chapter42A, title = "Older"), t1) } }
            assertFailsWith<LibraryStaleStateException>("stored twice") { db.write { it.remote.refreshEdition(fast, standard, t1) } }

            assertEquals(before, rows(path))
        }
    }

    @Test
    fun refreshNeverRestoresARemovedEditionAndAddingAgainDoes() = libraryTest { path ->
        val edition = withLibrary(path) { db -> db.add(db.addSource()).editionId }
        withLibrary(path) { db ->
            val before = db.read { it.remote.remoteChapters(edition) }
            val bookmarked = before[1].chapterId
            db.write { it.setBookmark(bookmarked, true) }
            val late = db.write { it.remote.beginRefresh(edition) }
            db.write { it.removeEdition(edition, t1) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.refreshEdition(late, standard, t1) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginRefresh(edition) } }
            assertEquals(t1, db.read { reader -> reader.editions(reader.series().single().id).single().removedAt })

            val source = db.read { it.remote.sources().single().id }
            val again = db.add(source)
            assertEquals(edition to Restored, again.editionId to again.outcome)
            assertEquals(before, db.read { it.remote.remoteChapters(edition) })
            assertTrue(db.read { it.isBookmarked(bookmarked) })
            assertFailsWith<LibraryStaleStateException>("a refresh from before the removal") {
                db.write { it.remote.refreshEdition(late, standard, t1) }
            }
        }
    }

    @Test
    fun addingAnEditionInTheLibraryChangesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val first = db.add(source)
            val before = rows(path)

            assertEquals(first.copy(outcome = AlreadyInLibrary), db.add(source, listing(title = "Other")))

            assertEquals(before, rows(path))
        }
    }

    @Test
    fun anEditionFromABackupIsReportedInTheLibraryAndOtherwiseLeftAsItIs() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val kept = db.add(source).editionId
            importOrigin(path, kept)
            val before = rows(path)

            val again = db.add(source)
            assertEquals(kept to AlreadyInLibrary, again.editionId to again.outcome)
            assertTrue(again.imported)
            assertEquals(before, rows(path))

            // Outside the library in the file's words, and here.
            for (state in listOf(false to false, false to true)) {
                membership(path, kept, source = state.first, imported = state.second)
                val outside = rows(path)
                assertFailsWith<ImportedEditionException>("added $state") { db.add(source) }
                assertEquals(outside, rows(path), "added $state")
            }

            // Removed here, which only Restore undoes.
            membership(path, kept, source = true, imported = true, removedAt = t1.toEpochMilliseconds())
            val removed = rows(path)
            assertFailsWith<ImportedEditionException> { db.add(source) }
            assertEquals(removed, rows(path))
            assertEquals(t1, db.read { reader -> reader.editions(reader.series().single().id).single().removedAt })

            // The source and the import disagree about the library.
            membership(path, kept, source = true, imported = false)
            val disagreeing = rows(path)
            assertFailsWith<ImportedEditionException> { db.add(source) }
            assertEquals(disagreeing, rows(path))
        }
    }

    /** The only edition of the only series. */
    private suspend fun LibraryDatabase.onlyEdition(): EditionRecord = read { it.editions(it.series().single().id).single() }

    private suspend fun LibraryDatabase.keep(source: SourceInstanceId, listing: RemoteEditionListing = standard): EditionId {
        val ticket = read { it.remote.sourceTicket(source) }
        return write { it.remote.keepForReading(ticket, listing, t0) }
    }

    @Test
    fun titleReadBeforeItIsAddedKeepsItsIdentitiesAndReadingWhenItIsAdded() = libraryTest { path ->
        val (source, edition) = withLibrary(path) { db ->
            val source = db.addSource()
            val edition = db.keep(source)
            assertEquals(emptyList(), db.read { it.readingHistory(10) }, "Opening made history.")
            source to edition
        }
        val (read, bookmarked) = withLibrary(path) { db -> db.chapterId(edition, "/seed/42a") to db.chapterId(edition, "/seed/42b") }
        resolve(path, read)
        withLibrary(path) { db ->
            db.write { it.saveReadingPosition(positionIn(read)) }
            db.write { it.setBookmark(bookmarked, true) }
        }

        val (chapters, progress) = withLibrary(path) { db ->
            val stored = db.onlyEdition()
            assertEquals(edition to false, stored.id to stored.added)
            assertEquals(null, stored.removedAt)
            assertEquals(emptyList(), db.read { it.remote.editionsTitled("Seed") })
            assertEquals(listOf(ReadingHistoryEntry(read, t1)), db.read { it.readingHistory(10, includeHidden = false) })
            db.read { reader -> reader.remote.remoteChapters(edition).associate { it.key to it.chapterId } to reader.readingProgress(read) }
        }
        assertTrue(progress.completed)

        withLibrary(path) { db ->
            val new = RemoteChapterListing("/seed/43", "Ch. 43", "43")
            val added = db.add(source, listing(new, chapter42A, chapter42B, chapter42Extra, title = "Renamed"))

            assertEquals(edition to Added, added.editionId to added.outcome)
            assertTrue(db.onlyEdition().added)
            assertEquals(listOf(edition), db.read { it.remote.editionsTitled("Renamed") })
            val stored = db.read { it.remote.remoteChapters(edition) }
            assertEquals(listOf("Ch. 43" to true), stored.filter { it.key == "/seed/43" }.map { it.name to it.listed })
            assertEquals(chapters, stored.filter { it.key != "/seed/43" }.associate { it.key to it.chapterId })
            assertEquals(progress, db.read { it.readingProgress(read) })
            assertTrue(db.read { it.isBookmarked(bookmarked) })
            assertEquals(listOf(ReadingHistoryEntry(read, t1)), db.read { it.readingHistory(10) })
            assertEquals(AlreadyInLibrary, db.add(source).outcome)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun readingAgainFromTheSourceLeavesAStoredEditionAsItIs() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val edition = db.keep(source)
            val other = listing(chapter42B, title = "Other")
            val unadded = rows(path)
            assertEquals(edition, db.keep(source, other))
            assertEquals(unadded, rows(path))

            // It is updated when the person opens it, which does not add it, and never on its own.
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginRefresh(edition) } }
            db.updateOpened(edition, standard.copy(seriesTitle = "Renamed"))
            assertEquals("Renamed", db.read { it.series() }.single().title)
            assertEquals(false, db.onlyEdition().added)

            db.add(source)
            val added = rows(path)
            assertEquals(edition, db.keep(source, other))
            assertEquals(added, rows(path))

            db.write { it.removeEdition(edition, t1) }
            val removed = rows(path)
            assertEquals(edition, db.keep(source, other))
            assertEquals(removed, rows(path))
            assertEquals(Restored, db.add(source).outcome)
        }
    }

    private suspend fun LibraryDatabase.updateOpened(edition: EditionId, listing: RemoteEditionListing) {
        val ticket = write { it.remote.beginOpening(edition) }
        write { it.remote.refreshEdition(ticket, listing, t1) }
    }

    @Test
    fun removedTitleReadAgainStaysRemovedAndShowsItsReadingOnceItIsBack() {
        val returns = mapOf<String, suspend (LibraryDatabase, SourceInstanceId, EditionId) -> Unit>(
            "restored" to { db, _, edition -> db.write { it.restoreEdition(edition) } },
            "added again" to { db, source, edition -> assertEquals(edition to Restored, db.add(source).let { it.editionId to it.outcome }) },
        )
        for ((case, comeBack) in returns) {
            libraryTest { path ->
                val (source, edition) = withLibrary(path) { db -> db.addSource().let { it to db.add(it).editionId } }
                val chapters = withLibrary(path) { db ->
                    db.write { it.removeEdition(edition, t0) }
                    assertFailsWith<LibraryStaleStateException>(case) { db.write { it.remote.beginRefresh(edition) } }
                    db.updateOpened(edition, listing(RemoteChapterListing("/seed/43", "Ch. 43", "43"), chapter42A, chapter42B, chapter42Extra))
                    listOf(db.chapterId(edition, "/seed/42a"), db.chapterId(edition, "/seed/43"))
                }
                chapters.forEach { resolve(path, it) }
                withLibrary(path) { db -> chapters.forEach { chapter -> db.write { it.saveReadingPosition(positionIn(chapter)) } } }

                withLibrary(path) { db ->
                    assertEquals(t0, db.onlyEdition().removedAt, case)
                    assertEquals(emptyList(), db.read { it.readingHistory(10) }, case)
                    assertEquals(emptyList(), db.read { it.remote.editionsTitled("Seed") }, case)
                    val progress = db.read { reader -> chapters.map { reader.readingProgress(it) } }
                    assertEquals(listOf(true, true), progress.map { it.completed }, case)

                    comeBack(db, source, edition)

                    assertEquals(null, db.onlyEdition().removedAt, case)
                    assertEquals(progress, db.read { reader -> chapters.map { reader.readingProgress(it) } }, case)
                    assertEquals(chapters.reversed(), db.read { it.readingHistory(10) }.map { it.chapterId }, case)
                    assertEquals(4, db.read { it.chapters(edition) }.size, case)
                }
                assertEquals(emptyList(), integrityProblems(path), case)
            }
        }
    }

    @Test
    fun openingATitleIsEndedByItsRemovalAndByChangesOfItsSource() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val edition = db.add(source).editionId
            val local = db.write { it.importEdition(singleChapterEdition("Local", "local/Local")) }.editionId
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginOpening(local) } }
            val beforeRemoval = db.write { it.remote.beginOpening(edition) }
            db.write { it.removeEdition(edition, t1) }
            val beforeChange = db.write { it.remote.beginOpening(edition) }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.refreshEdition(beforeRemoval, standard, t1) } }

            db.write { it.remote.setSourceEnabled(source, false) }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginOpening(edition) } }
            db.write { it.remote.setSourceEnabled(source, true) }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.refreshEdition(beforeChange, standard, t1) } }
        }
    }

    @Test
    fun titleReadInOneProfileGivesNothingToTheSameTitleInAnother() = libraryTest { path ->
        val (first, second) = withLibrary(path) { db ->
            val sources = db.write { writer ->
                val origin = writer.origin()
                listOf(configuration(), configuration(profile = SourceProfileId.random())).map { writer.remote.addSource(it, origin, SourceLabels()) }
            }
            db.keep(sources[0]) to sources[1]
        }
        val read = withLibrary(path) { db -> db.chapterId(first, "/seed/42a") }
        resolve(path, read)

        withLibrary(path) { db ->
            db.write { it.saveReadingPosition(positionIn(read)) }
            val added = db.add(second)

            assertEquals(Added, added.outcome)
            assertNotEquals(first, added.editionId)
            db.read { reader ->
                assertEquals(listOf(false, true), reader.series().map { reader.editions(it.id).single().added })
                assertEquals(false, reader.readingProgress(reader.remote.remoteChapters(added.editionId).first().chapterId).completed)
                assertEquals(listOf(read), reader.readingHistory(10).map { it.chapterId })
            }
        }
    }

    @Test
    fun titleThatWasOnlyReadIsNotRemovedRestoredOrOrganized() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.keep(db.addSource())
            val category = db.write { it.createCategory("Fixture Reading") }
            val before = rows(path)
            val changes = mapOf<String, (LibraryWriter) -> Unit>(
                "removed" to { it.removeEdition(edition, t1) },
                "restored" to { it.restoreEdition(edition) },
                "favorite" to { it.setFavorite(edition, true) },
                "categorized" to { it.setCategoryMembership(edition, category, true) },
            )

            for ((case, change) in changes) assertFailsWith<LibraryStaleStateException>(case) { db.write(change) }

            assertEquals(before, rows(path))
            assertEquals(emptyList(), db.read { it.categoriesOf(edition) })
        }
    }

    @Test
    fun requestThatEndedStoresNothingToRead() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { it.remote.setSourceEnabled(source, false) }
            db.write { it.remote.setSourceEnabled(source, true) }
            val before = rows(path)

            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.keepForReading(ticket, standard, t0) } }

            assertEquals(before, rows(path))
        }
    }

    @Test
    fun localEditionWithTheSameTitleIsReportedAndStaysSeparate() = libraryTest { path ->
        withLibrary(path) { db ->
            val local = db.write { it.importEdition(singleChapterEdition("Seed", "local/Seed")) }
            val spaced = db.write { it.importEdition(singleChapterEdition("Moon\u3000\u00a0Sky", "local/Moon")) }
            val bindings = db.read { it.localFileBindings() }
            val source = db.addSource()

            assertEquals(listOf(local.editionId), db.read { it.remote.editionsTitled("  SEED ") })
            assertEquals(emptyList(), db.read { it.remote.editionsTitled("Seed 2") })
            assertEquals(listOf(spaced.editionId), db.read { it.remote.editionsTitled("moon sky") })
            assertEquals(listOf(spaced.editionId), db.read { it.remote.editionsTitled("\u3000Moon \t Sky") })
            val remote = db.add(source)

            assertNotEquals(local.seriesId, remote.seriesId)
            assertEquals(null, db.read { it.remote.remoteEdition(local.editionId) })
            db.refresh(remote.editionId, standard)
            db.write { it.importEdition(singleChapterEdition("Seed", "local/Seed")) }
            assertEquals(bindings, db.read { it.localFileBindings() })
            assertEquals(1, db.read { it.manifestRevisions(local.chapters.single().chapterId) }.size)
            db.write { it.removeEdition(local.editionId, t1) }
            assertEquals(listOf(remote.editionId), db.read { it.remote.editionsTitled("Seed") })
        }
    }

    @Test
    fun legacySourceReferenceNeverMatchesARemoteEdition() = libraryTest { path ->
        withLibrary(path) { db ->
            val reference = SourceReference(komgaIds[0].toString(), "/seed/series")
            val local = db.write { it.importEdition(singleChapterEdition("Seed", "local/Seed", reference)) }
            val remote = db.add(db.addSource())

            assertNotEquals(local.seriesId, remote.seriesId)
            assertEquals(listOf(reference, null), db.read { it.series() }.map { it.source })
        }
    }

    @Test
    fun resultsAskedForBeforeAChangeOfTheSourceAreRefused() {
        val changes = mapOf<String, (LibraryWriter, SourceInstance) -> Unit>(
            "turned off" to { writer, source -> writer.remote.setSourceEnabled(source.id, false) },
            "turned off and on again" to { writer, source ->
                writer.remote.setSourceEnabled(source.id, false)
                writer.remote.setSourceEnabled(source.id, true)
            },
            "connected again" to { writer, source ->
                writer.remote.reconnectSource(source.id, source.connection, SourceOrigin(checkNotNull(source.repositoryId), source.signer))
            },
            "repository turned off" to { writer, source -> writer.catalog.setRepositoryEnabled(checkNotNull(source.repositoryId), false) },
            "repository removed" to { writer, source -> writer.catalog.removeRepository(checkNotNull(source.repositoryId)) },
            "extension removed" to { writer, _ -> writer.activation.remove(packageName) },
            "extension replaced" to { writer, source -> writer.approve(checkNotNull(source.repositoryId), versionCode = 2) },
            "Runtime replaced" to { writer, _ -> writer.runtime(versionCode = 2) },
            "Runtime removed" to { writer, _ -> writer.activation.remove(RuntimePackage.NAME) },
        )
        for ((case, change) in changes) {
            libraryTest { path ->
                withLibrary(path) { db ->
                    db.write { it.runtime() }
                    val source = db.addSource()
                    val edition = db.add(source).editionId
                    val adding = db.read { it.remote.sourceTicket(source) }
                    val refreshing = db.write { it.remote.beginRefresh(edition) }
                    db.write { writer -> change(writer, checkNotNull(writer.remote.source(source))) }
                    val before = rows(path)

                    assertFailsWith<LibraryStaleStateException>(case) { db.write { it.remote.addEdition(adding, standard.copy(seriesKey = "/new"), t1) } }
                    assertFailsWith<LibraryStaleStateException>(case) { db.write { it.remote.refreshEdition(refreshing, standard, t1) } }
                    assertEquals(before, rows(path), case)
                }
            }
        }
    }

    @Test
    fun resultsAskedForBeforeTheSourceWentAwayAndCameBackAreRefused() {
        val aways = mapOf<String, Pair<(LibraryWriter, SourceOrigin) -> Unit, (LibraryWriter, SourceOrigin) -> Unit>>(
            "repository off" to Pair(
                { writer, origin -> writer.catalog.setRepositoryEnabled(origin.repositoryId, false) },
                { writer, origin -> writer.catalog.setRepositoryEnabled(origin.repositoryId, true) },
            ),
            "another version" to Pair(
                { writer, origin -> writer.approve(origin.repositoryId, versionCode = 2) },
                { writer, origin -> writer.approve(origin.repositoryId, versionCode = 1) },
            ),
            "extension removed" to Pair(
                { writer, _ -> writer.activation.remove(packageName) },
                { writer, origin -> writer.approve(origin.repositoryId, versionCode = 1) },
            ),
            "Runtime repository off" to Pair(
                { writer, _ -> writer.catalog.setRepositoryEnabled(checkNotNull(writer.active(RuntimePackage.NAME).repositoryId), false) },
                { writer, _ -> writer.catalog.setRepositoryEnabled(checkNotNull(writer.active(RuntimePackage.NAME).repositoryId), true) },
            ),
            "Runtime removed" to Pair({ writer, _ -> writer.activation.remove(RuntimePackage.NAME) }, { writer, _ -> writer.runtime() }),
            "another origin" to Pair(
                { writer, _ -> writer.origin("https://two.example/index.pb") },
                { writer, origin -> writer.approve(origin.repositoryId, versionCode = 1) },
            ),
        )
        for ((away, change) in aways) for (together in listOf(false, true)) {
            val case = if (together) "$away in one write" else away
            libraryTest { path ->
                withLibrary(path) { db ->
                    db.write { it.runtime() }
                    val source = db.addSource()
                    val edition = db.add(source).editionId
                    val origin = checkNotNull(db.read { it.remote.source(source) }).let { SourceOrigin(checkNotNull(it.repositoryId), it.signer) }
                    val adding = db.read { it.remote.sourceTicket(source) }
                    val refreshing = db.write { it.remote.beginRefresh(edition) }
                    if (!together) {
                        db.write { change.first(it, origin) }
                        assertNotEquals(adding, runCatching { db.read { it.remote.sourceTicket(source) } }.getOrNull(), case)
                    }
                    // A request asked for in the transaction that brings the source back is a new one.
                    val begun = db.write { writer ->
                        if (together) change.first(writer, origin)
                        change.second(writer, origin)
                        writer.remote.beginRefresh(edition)
                    }
                    val before = rows(path)

                    val other = standard.copy(seriesKey = "/new")
                    assertFailsWith<LibraryStaleStateException>(case) { db.write { it.remote.addEdition(adding, other, t1) } }
                    assertFailsWith<LibraryStaleStateException>(case) { db.write { it.remote.refreshEdition(refreshing, standard, t1) } }
                    assertEquals(before, rows(path), case)

                    db.write { it.remote.refreshEdition(begun, standard, t1) }
                    assertEquals(Added, db.add(source, other).outcome, case)
                }
            }
        }
    }

    @Test
    fun listingChangedToRepeatAKeyIsRefusedAndKeepsTheStoredOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add(db.addSource()).editionId
            val ticket = db.write { it.remote.beginRefresh(edition) }
            val chapters = mutableListOf(chapter42A)
            val listing = RemoteEditionListing("/seed/series", "Renamed", chapters)
            chapters += chapter42A.copy(name = "Another")
            val before = rows(path)

            assertEquals("/seed/42a", assertFailsWith<RepeatedChapterKeyException> { db.write { it.remote.refreshEdition(ticket, listing, t1) } }.key)

            assertEquals(before, rows(path))
        }
    }

    @Test
    fun tryingAnotherVersionThatFailsKeepsRequests() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val ticket = db.read { it.remote.sourceTicket(source) }
            val candidate = PackageApproval(
                checkNotNull(db.read { it.remote.source(source) }?.repositoryId), packageName, key, 2, Sha256("2".padStart(64, '0')), PackageFormat.Apk,
            )
            db.write { it.activation.startProbe(candidate, snapshot = 1) }
            db.write { it.activation.abandonProbe(candidate) }

            assertEquals(Added, db.write { it.remote.addEdition(ticket, standard, t0) }.outcome)
        }
    }

    @Test
    fun checkingTheActiveExtensionBesideTheRuntimeKeepsRequests() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.runtime() }
            val source = db.addSource()
            val ticket = db.read { it.remote.sourceTicket(source) }
            val running = db.read { reader -> listOf(packageName, RuntimePackage.NAME).map { reader.active(it) } }
            db.write { writer ->
                running.forEach { writer.activation.startProbe(it, checkNotNull(writer.catalog.repository(checkNotNull(it.repositoryId))).snapshot) }
            }
            db.write { writer -> running.forEach(writer.activation::abandonProbe) }

            assertEquals(Added, db.write { it.remote.addEdition(ticket, standard, t0) }.outcome)
        }
    }

    @Test
    fun startEndsRequestsWhenAnEarlierVersionReplacesADamagedOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            db.write { writer -> writer.approve(checkNotNull(writer.remote.source(source)?.repositoryId), versionCode = 2) }
            val digest = db.read { it.active(packageName) }.digest
            val ticket = db.read { it.remote.sourceTicket(source) }

            db.write { it.activation.recover(damaged = emptySet(), unreadable = setOf(digest)) }
            assertEquals(ticket, db.read { it.remote.sourceTicket(source) })

            db.write { it.activation.recover(damaged = setOf(digest)) }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.addEdition(ticket, standard, t0) } }
            assertEquals(Added, db.add(source).outcome)
        }
    }

    @Test
    fun onlySourcesTheRepositoryListsForTheExtensionAreConnected() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            assertFailsWith<LibraryStaleStateException>("not listed") {
                db.write { it.remote.addSource(configuration(SourceId(7)), origin, SourceLabels()) }
            }
            assertFailsWith<LibraryStaleStateException>("the Runtime has no sources") {
                db.write { writer ->
                    val runtime = SourceOrigin(writer.runtime(), otherKey)
                    writer.remote.addSource(SourceConfiguration(RuntimePackage.NAME, SourceId(1), null, SourceProfileId.Default), runtime, SourceLabels())
                }
            }

            val source = db.write { it.remote.addSource(configuration(), origin, SourceLabels()) }
            val edition = db.add(source).editionId
            val other = db.write { writer ->
                val id = writer.catalog.addRepository("https://two.example/index.pb")
                writer.publish(id, sources = listOf(komgaIds[1]))
                writer.approve(id)
            }
            assertFailsWith<LibraryStaleStateException>("the other repository does not list this source") {
                db.write { it.remote.reconnectSource(source, checkNotNull(it.remote.source(source)).connection, other) }
            }
            assertEquals(origin.repositoryId, db.read { it.remote.source(source) }?.repositoryId)
            assertEquals(3, db.read { it.remote.remoteChapters(edition) }.size)
        }
    }

    @Test
    fun listingOfAnotherVersionSetsUpNoSourceOfTheActiveOneAndKeepsRequests() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val stored = checkNotNull(db.read { it.remote.source(source) })
            val origin = SourceOrigin(checkNotNull(stored.repositoryId), key)
            val ticket = db.read { it.remote.sourceTicket(source) }
            val new = SourceId(7)
            db.write { it.publish(origin.repositoryId, sources = komgaIds + new, versionCode = 2) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.addSource(configuration(new), origin, SourceLabels()) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.reconnectSource(source, stored.connection, origin) } }
            assertEquals(Added, db.write { it.remote.addEdition(ticket, standard, t0) }.outcome)

            db.write { it.approve(origin.repositoryId, versionCode = 2) }
            assertEquals(new, db.write { writer -> writer.remote.source(writer.remote.addSource(configuration(new), origin, SourceLabels())) }?.configuration?.sourceId)
        }
    }

    @Test
    fun reconnectionDecidedBeforeTheRepositoryChangedIsRefused() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val first = checkNotNull(db.read { it.remote.source(source) }?.repositoryId)
            db.write { it.catalog.setRepositoryEnabled(first, false) }
            val whileOff = checkNotNull(db.read { it.remote.source(source) }).connection
            assertFailsWith<LibraryStaleStateException>("turned on in the same write") {
                db.write { writer ->
                    writer.catalog.setRepositoryEnabled(first, true)
                    writer.remote.reconnectSource(source, whileOff, SourceOrigin(first, key))
                }
            }

            val second = db.write { it.origin("https://two.example/index.pb") }
            val beforeRemoval = checkNotNull(db.read { it.remote.source(source) }).connection
            db.write { it.catalog.removeRepository(first) }
            assertFailsWith<LibraryStaleStateException>("removed while it was off") {
                db.write { it.remote.reconnectSource(source, beforeRemoval, second) }
            }

            db.write { it.remote.reconnectSource(source, checkNotNull(it.remote.source(source)).connection, second) }
            assertEquals(second.repositoryId, db.read { it.remote.source(source) }?.repositoryId)
            val ticket = db.read { it.remote.sourceTicket(source) }
            assertEquals(Added, db.write { it.remote.addEdition(ticket, standard, t0) }.outcome)
        }
    }

    @Test
    fun connectionReadAfterAChangeInTheSameWriteIsCurrent() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val first = checkNotNull(db.read { it.remote.source(source) }?.repositoryId)
            val second = db.write { it.origin("https://two.example/index.pb") }
            val read = db.write { writer ->
                writer.catalog.removeRepository(first)
                val found = checkNotNull(writer.remote.source(source))
                assertEquals(listOf(found), writer.remote.sources())
                found
            }
            assertEquals(read, db.read { it.remote.source(source) })

            db.write { it.remote.reconnectSource(source, checkNotNull(it.remote.source(source)).connection, second) }
            val third = db.write { it.origin("https://three.example/index.pb") }
            db.write { writer ->
                writer.catalog.removeRepository(second.repositoryId)
                writer.remote.reconnectSource(source, writer.remote.sources().single().connection, third)
            }
            assertEquals(third.repositoryId, db.read { it.remote.source(source) }?.repositoryId)
        }
    }

    @Test
    fun readingASourceAfterSqliteRolledBackChangesNothing() = libraryTest { path ->
        val source = withLibrary(path) { it.addSource() }
        // Leaves a change for the next read in a write to settle.
        withRawConnection(path) { it.execSQL("UPDATE source_instance SET extension = NULL") }
        val before = rows(path)
        val reads = listOf<(LibraryWriter) -> Any?>(
            { it.remote.sources() }, { it.remote.source(source) }, { it.remote.sourceTicket(source) },
        )
        for (read in reads) {
            lateinit var connection: SQLiteConnection
            val driver = object : SQLiteDriver {
                override fun open(fileName: String): SQLiteConnection = BundledSQLiteDriver().open(fileName).also { connection = it }
            }
            LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
                assertFailsWith<IllegalStateException> {
                    db.write { writer ->
                        connection.execSQL("ROLLBACK")
                        read(writer)
                    }
                }
            }
            assertEquals(before, rows(path))
        }
    }

    @Test
    fun missingSourceAndEndedConnectionLeaveTheWriteUsable() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            db.write { it.remote.setSourceEnabled(source, false) }
            db.write { writer ->
                assertEquals(null, writer.remote.source(SourceInstanceId("none")))
                assertFailsWith<LibraryStaleStateException> { writer.remote.sourceTicket(source) }
                writer.remote.setSourceLabels(source, SourceLabels("Komga"))
            }
            assertEquals("Komga", db.read { it.remote.source(source) }?.labels?.name)
        }
    }

    @Test
    fun catalogRefreshKeepsSourcesConnected() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val ticket = db.read { it.remote.sourceTicket(source) }
            db.write { it.publish(checkNotNull(it.remote.source(source)?.repositoryId)) }

            assertEquals(Added, db.write { it.remote.addEdition(ticket, standard, t0) }.outcome)
        }
    }

    @Test
    fun sourceOfARemovedRepositoryKeepsItsLibraryUntilItIsConnectedAgain() = libraryTest { path ->
        val address = "https://one.example/index.pb"
        val (source, edition) = withLibrary(path) { db -> db.addSource().let { it to db.add(it).editionId } }
        val chapters = withLibrary(path) { db ->
            db.write { it.remote.setSourceEnabled(source, false) }
            db.write { writer -> writer.catalog.removeRepository(writer.catalog.repositories().single().id) }
            db.read { it.remote.remoteChapters(edition) }
        }

        withLibrary(path) { db ->
            val orphaned = checkNotNull(db.read { it.remote.source(source) })
            assertEquals(null to address, orphaned.repositoryId to orphaned.repositoryAddress)
            assertEquals("Komga", orphaned.displayName)
            assertEquals(chapters, db.read { it.remote.remoteChapters(edition) })

            // Adding the same repository and approving the same extension again connects nothing by itself.
            val origin = db.write { it.origin(address) }
            db.write { it.remote.setSourceEnabled(source, true) }
            assertFailsWith<LibraryStaleStateException> { db.read { it.remote.sourceTicket(source) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginRefresh(edition) } }
            assertFailsWith<LibraryStaleStateException>("decided on an earlier connection") {
                db.write { it.remote.reconnectSource(source, orphaned.connection, origin) }
            }

            val current = checkNotNull(db.read { it.remote.source(source) })
            db.write { it.remote.reconnectSource(source, current.connection, origin) }
            db.refresh(edition, standard)
            assertEquals(chapters, db.read { it.remote.remoteChapters(edition) })
            assertEquals(origin.repositoryId, db.read { it.remote.source(source) }?.repositoryId)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun anotherOriginStartsEmptyAndNeverInheritsALibrary() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val first = db.add(source)
            val before = db.read { it.remote.remoteChapters(first.editionId) }
            val other = db.write { it.origin("https://two.example/index.pb", otherKey) }

            assertFailsWith<LibraryStaleStateException> { db.read { it.remote.sourceTicket(source) } }
            val separate = db.write { it.remote.addSource(configuration(), other, SourceLabels("Komga")) }
            val second = db.add(separate)

            assertEquals(Added, second.outcome)
            assertNotEquals(first.editionId, second.editionId)
            assertEquals(before, db.read { it.remote.remoteChapters(first.editionId) })
            val taken = assertFailsWith<SourceInstanceExistsException> {
                db.write { it.remote.reconnectSource(source, checkNotNull(it.remote.source(source)).connection, other) }
            }
            assertEquals(separate, taken.existing)
        }
    }

    @Test
    fun anotherSignerInTheSameRepositoryNeedsAnExplicitReconnection() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val edition = db.add(source).editionId
            val before = db.read { it.remote.remoteChapters(edition) }
            val origin = db.write { writer ->
                val repository = checkNotNull(writer.remote.source(source)?.repositoryId)
                writer.publish(repository, otherKey, versionCode = 2)
                writer.approve(repository, otherKey, versionCode = 2)
            }

            assertFailsWith<LibraryStaleStateException> { db.read { it.remote.sourceTicket(source) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.remote.beginRefresh(edition) } }

            db.write { it.remote.reconnectSource(source, checkNotNull(it.remote.source(source)).connection, origin) }
            db.refresh(edition, standard)
            assertEquals(before, db.read { it.remote.remoteChapters(edition) })
            assertEquals(otherKey, db.read { it.remote.source(source) }?.signer)
        }
    }

    @Test
    fun sourceNeedsAnApprovalFromItsExactOrigin() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            val unapproved = db.write { writer -> writer.catalog.addRepository("https://two.example/index.pb").also { writer.publish(it) } }

            for (wrong in listOf(origin.copy(signer = otherKey), origin.copy(repositoryId = unapproved), origin.copy(repositoryId = RepositoryId("none")))) {
                assertFailsWith<LibraryStaleStateException> { db.write { it.remote.addSource(configuration(), wrong, SourceLabels()) } }
            }
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.remote.addSource(configuration().copy(packageName = "app.example.other"), origin, SourceLabels()) }
            }
            assertEquals(emptyList(), db.read { it.remote.sources() })
        }
    }

    @Test
    fun labelsChangeWithoutEndingRequests() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val before = checkNotNull(db.read { it.remote.source(source) })
            val ticket = db.read { it.remote.sourceTicket(source) }
            val labels = SourceLabels("Komga (2)", "ja", "Family")
            db.write { it.remote.setSourceLabels(source, labels) }
            db.write { it.remote.setSourceEnabled(source, true) }

            assertEquals(before.copy(labels = labels), db.read { it.remote.source(source) })
            assertEquals(ticket, db.read { it.remote.sourceTicket(source) })
        }
    }

    @Test
    fun refusedWriteRollsBackTheWholeTransactionEvenWhenCaught() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val edition = db.add(source).editionId
            val stale = db.write { it.remote.beginRefresh(edition) }
            db.write { it.remote.beginRefresh(edition) }
            val ticket = db.read { it.remote.sourceTicket(source) }
            val before = rows(path)

            assertFailsWith<LibraryStaleStateException> {
                db.write { writer ->
                    writer.remote.addEdition(ticket, standard.copy(seriesKey = "/other"), t1)
                    runCatching { writer.remote.refreshEdition(stale, standard, t1) }
                }
            }
            assertFailsWith<IllegalArgumentException>("a listing of another series") {
                val current = db.write { it.remote.beginRefresh(edition) }
                db.write { it.remote.refreshEdition(current, standard.copy(seriesKey = "/other"), t1) }
            }

            // Beginning the last refresh is the only change.
            assertEquals(before.filterNot { it.startsWith("remote_edition") }, rows(path).filterNot { it.startsWith("remote_edition") })
            assertEquals(1, db.read { it.series() }.size)
        }
    }

    @Test
    fun chapterWithoutPagesRefusesReadingStateAndKeepsABookmark() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add(db.addSource()).editionId
            val chapter = db.chapterId(edition, "/seed/42a")
            db.write { it.setBookmark(chapter, true) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.markRead(chapter, ManifestRevisionId("none"), 0) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.resetReading(chapter, 0) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.saveReadingPosition(positionIn(chapter)) } }

            assertEquals(ReadingProgress(chapter, 0, null, null, null), db.read { it.readingProgress(chapter) })
            assertTrue(db.read { it.isBookmarked(chapter) })
        }
    }

    private val firstDigest = "1a".repeat(32)
    private val otherDigest = "2b".repeat(32)
    private val size = PageSize(800, 1200, 12_345)

    private suspend fun LibraryDatabase.ticket(source: SourceInstanceId): SourceTicket = read { it.remote.sourceTicket(source) }

    private suspend fun LibraryDatabase.storePages(ticket: SourceTicket, chapter: ChapterId, count: Int, replacing: ManifestRevisionId? = null) =
        write { it.remote.storePages(ticket, chapter, replacing, count) }

    private suspend fun LibraryDatabase.pagesOf(chapter: ChapterId): ManifestRevision = read { it.manifestRevisions(chapter).last() }

    @Test
    fun chapterFromASourceKeepsItsPagesAndTheirFirstDigestsAcrossARestart() = libraryTest { path ->
        val (chapter, stored) = withLibrary(path) { db ->
            val source = db.addSource()
            val chapter = db.chapterId(db.add(source).editionId, "/seed/42a")
            val revision = db.storePages(db.ticket(source), chapter, 3)
            val ticket = db.ticket(source)
            val digest = db.write { it.remote.establishPage(ticket, chapter, revision.id, revision.pages[1].id, firstDigest, size, PageOrientation.Rotate90) }
            assertEquals(firstDigest, digest)
            chapter to revision
        }
        assertEquals(listOf("1", "2", "3"), stored.pages.map { it.entryName })
        assertEquals(listOf(0, 1, 2), stored.pages.map { it.sourceOrdinal })
        assertTrue(stored.pages.all { it.contentSha256 == null && it.failure == null && it.size == null })

        withLibrary(path) { db ->
            val reopened = db.pagesOf(chapter)
            assertEquals(stored.id, reopened.id)
            assertEquals(stored.pages.map { it.id }, reopened.pages.map { it.id })
            assertEquals(listOf(null, firstDigest, null), reopened.pages.map { it.contentSha256 })
            assertEquals(size, reopened.pages[1].size)
            assertEquals(PageOrientation.Rotate90, reopened.pages[1].orientation)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun laterReadOfAPageGetsTheDigestOfTheFirstOneAndReplacesNothing() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val chapter = db.chapterId(db.add(source).editionId, "/seed/42a")
            val ticket = db.ticket(source)
            val revision = db.storePages(ticket, chapter, 1)
            val page = revision.pages.single().id
            db.write { it.remote.establishPage(ticket, chapter, revision.id, page, firstDigest, size, PageOrientation.Normal) }

            val digest = db.write { it.remote.establishPage(ticket, chapter, revision.id, page, otherDigest, PageSize(1, 1, 1), PageOrientation.Rotate180) }

            assertEquals(firstDigest, digest)
            assertEquals(size, db.pagesOf(chapter).pages.single().size)
        }
    }

    @Test
    fun replacingPagesNeedsTheRevisionThePersonSawAndKeepsTheEarlierOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val chapter = db.chapterId(db.add(source).editionId, "/seed/42a")
            val ticket = db.ticket(source)
            val first = db.storePages(ticket, chapter, 2)
            db.write { it.remote.establishPage(ticket, chapter, first.id, first.pages[0].id, firstDigest, size, PageOrientation.Normal) }

            assertFailsWith<LibraryStaleStateException> { db.storePages(ticket, chapter, 3) }
            val second = db.storePages(ticket, chapter, 3, replacing = first.id)
            assertFailsWith<LibraryStaleStateException> { db.storePages(ticket, chapter, 4, replacing = first.id) }

            assertEquals(2, second.revision)
            assertEquals(listOf(null, null, null), second.pages.map { it.contentSha256 })
            assertEquals(listOf(first.id, second.id), db.read { reader -> reader.manifestRevisions(chapter).map { it.id } })
            // A page still on its way from before the replacement.
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.remote.establishPage(ticket, chapter, first.id, first.pages[1].id, otherDigest, size, PageOrientation.Normal) }
            }
        }
    }

    @Test
    fun pagesAnsweredToAnEndedPermissionOrAnotherSourceStoreNothing() = libraryTest { path ->
        val chapters = withLibrary(path) { db ->
            val (one, two) = db.write { writer ->
                val origin = writer.origin()
                komgaIds.take(2).map { writer.remote.addSource(configuration(it), origin, SourceLabels()) }
            }
            val chapters = listOf(one, two).map { db.chapterId(db.add(it).editionId, "/seed/42a") }
            val revision = db.storePages(db.ticket(one), chapters[0], 1)
            val page = revision.pages.single().id
            val ended = db.ticket(one)
            val other = db.ticket(two)
            db.write { it.remote.setSourceEnabled(one, false) }
            db.write { it.remote.setSourceEnabled(one, true) }

            for (ticket in listOf(ended, other)) {
                assertFailsWith<LibraryStaleStateException> { db.storePages(ticket, chapters[0], 2, replacing = revision.id) }
                assertFailsWith<LibraryStaleStateException> {
                    db.write { it.remote.establishPage(ticket, chapters[0], revision.id, page, firstDigest, size, PageOrientation.Normal) }
                }
            }
            assertFailsWith<LibraryStaleStateException> { db.storePages(db.ticket(one), chapters[1], 1) }
            // A page of another chapter.
            val mine = db.storePages(other, chapters[1], 1)
            assertFailsWith<LibraryStaleStateException> {
                db.write { it.remote.establishPage(other, chapters[1], mine.id, page, firstDigest, size, PageOrientation.Normal) }
            }
            chapters
        }
        withLibrary(path) { db ->
            assertEquals(listOf(1, 1), chapters.map { db.pagesOf(it).revision })
            assertEquals(listOf(null, null), chapters.map { db.pagesOf(it).pages.single().contentSha256 })
        }
    }

    @Test
    fun chapterOfLocalFilesOrWithoutPagesIsRefused() = libraryTest { path ->
        withLibrary(path) { db ->
            val source = db.addSource()
            val chapter = db.chapterId(db.add(source).editionId, "/seed/42a")
            val ticket = db.ticket(source)
            assertFailsWith<IllegalArgumentException> { db.storePages(ticket, chapter, 0) }
            assertFailsWith<LibraryStaleStateException> { db.storePages(ticket, ChapterId("unknown"), 1) }
            assertEquals(emptyList(), db.read { it.manifestRevisions(chapter) })

            val files = LocalChapterImport("local/Seed/Ch. 1.cbz", "1", null, listOf(LocalPageImport("1.png", 0, firstDigest, size = size)), kind = ChapterKind.Archive)
            val local = db.write { it.importEdition(LocalEditionImport("Seed", null, null, listOf(files))) }.chapters.single().chapterId
            val before = db.read { it.manifestRevisions(local) }
            assertFailsWith<LibraryStaleStateException> { db.storePages(ticket, local, 2, replacing = before.single().id) }
            assertEquals(before, db.read { it.manifestRevisions(local) })
        }
    }
}
