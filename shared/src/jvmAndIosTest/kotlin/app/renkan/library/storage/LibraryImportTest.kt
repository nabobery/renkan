package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ChapterImportOutcome.Created
import app.renkan.library.storage.ChapterImportOutcome.Revised
import app.renkan.library.storage.ChapterImportOutcome.Unchanged
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class LibraryImportTest {

    private val standard = SyntheticSeed.standard
    private val collector = SyntheticSeed.collector

    @Test
    fun importingTheSeedTwiceAcrossReopensKeepsOneCopyOfEachIdentity() = libraryTest { path ->
        val first = withLibrary(path) { db -> db.write { writer -> SyntheticSeed.editions.map(writer::importEdition) } }
        val afterFirst = withLibrary(path) { it.contents() }

        val second = withLibrary(path) { db -> db.write { writer -> SyntheticSeed.editions.map(writer::importEdition) } }

        withLibrary(path) { db ->
            assertEquals(afterFirst, db.contents())
            assertEquals(SyntheticSeed.expectedShape(), db.shape())
            assertEquals(LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10), db.counts())
        }
        assertEquals(first.map { it.copy(chapters = it.chapters.map { c -> c.copy(outcome = Unchanged) }) }, second)
        assertEquals(List(8) { Created }, first.flatMap { it.chapters }.map { it.outcome })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun translationsOfOneNumberTheExtraAndSameNamedFilesStayDistinct() = libraryTest { path ->
        withLibrary(path) { db ->
            val (standardResult, collectorResult) = db.write { writer -> SyntheticSeed.editions.map(writer::importEdition) }
            val chapters = db.read { it.chapters(standardResult.editionId) }

            val fortyTwo = chapters.filter { it.number == "42" }
            assertEquals(listOf("A", "B"), fortyTwo.map { it.translation })
            assertEquals(2, fortyTwo.map { it.id }.toSet().size)
            assertEquals(listOf(null), chapters.filter { it.number == "42.5" }.map { it.translation })
            assertEquals(listOf("41", "42", "42", "42.5", "43"), chapters.map { it.number })

            assertNotEquals(standardResult.seriesId, collectorResult.seriesId)
            assertNotEquals(standardResult.chapters[0].chapterId, collectorResult.chapters[0].chapterId)
            assertEquals(5 + 3, (standardResult.chapters + collectorResult.chapters).map { it.chapterId }.toSet().size)
        }
    }

    @Test
    fun sameTitleNumbersAndPagesUnderNewReferencesGetNewIdentities() = libraryTest { path ->
        val elsewhere = standard.copy(
            containerReference = "elsewhere",
            chapters = standard.chapters.map { it.copy(fileReference = "elsewhere/" + it.fileReference) },
        )
        withLibrary(path) { db ->
            val original = db.write { it.importEdition(standard) }
            val copy = db.write { it.importEdition(elsewhere) }

            assertNotEquals(original.seriesId, copy.seriesId)
            assertNotEquals(original.editionId, copy.editionId)
            assertEquals(emptySet(), original.chapters.map { it.chapterId }.toSet() intersect copy.chapters.map { it.chapterId }.toSet())
            assertEquals(List(2) { standard.seriesTitle }, db.read { reader -> reader.series().map { it.title } })
        }
    }

    @Test
    fun knownChapterFoundThroughItsFileJoinsItsEditionWithoutTheContainer() = libraryTest { path ->
        withLibrary(path) { db ->
            val first = db.write { it.importEdition(standard) }
            val laterChapter = LocalChapterImport("${standard.containerReference}/Ch. 44.cbz", "44", null, pagesNamed("1.png"))
            val again = standard.copy(containerReference = null, chapters = listOf(standard.chapters[0], laterChapter))

            val second = db.write { it.importEdition(again) }

            assertEquals(first.editionId, second.editionId)
            assertEquals(listOf(Unchanged, Created), second.chapters.map { it.outcome })
            assertEquals(6, db.read { it.chapters(first.editionId).size })
        }
    }

    @Test
    fun changedPageListAddsARevisionAndKeepsEarlierPageReferences() = libraryTest { path ->
        val chapter = standard.chapters[0]
        val longer = standard.copy(chapters = listOf(chapter.copy(pages = (chapter.pageNames + "4.png").asPages())))
        withLibrary(path) { db ->
            val first = db.write { it.importEdition(standard) }.chapters[0]
            val before = db.read { it.manifestRevisions(first.chapterId) }

            val revised = db.write { it.importEdition(longer) }.chapters[0]
            val repeated = db.write { it.importEdition(longer) }.chapters[0]

            assertEquals(first.chapterId, revised.chapterId)
            assertEquals(Revised, revised.outcome)
            assertEquals(revised.copy(outcome = Unchanged), repeated)
            val revisions = db.read { it.manifestRevisions(first.chapterId) }
            assertEquals(listOf(1, 2), revisions.map { it.revision })
            assertEquals(before, revisions.take(1))
            assertEquals(revised.manifestRevisionId, revisions[1].id)
            assertEquals(listOf("1.png", "2.png", "3.png", "4.png"), revisions[1].pages.map { it.entryName })
            assertEquals(7, (revisions[0].pages + revisions[1].pages).map { it.id }.toSet().size)
        }
    }

    @Test
    fun entryNamesAndOrdinalsAreKeptVerbatim() = libraryTest { path ->
        val composed = "page-13-café.png"
        val decomposed = "page-13-café.png"
        val names = listOf(composed, decomposed, "dup.png", "dup.png", " spaced  name .png", "日本/01.png")
        val chapter = LocalChapterImport("unicode/chapter.cbz", null, null, names.asPages())
        val edition = LocalEditionImport("Unicode", null, null, listOf(chapter))
        val swapped = edition.copy(chapters = listOf(chapter.copy(pages = (listOf(decomposed, composed) + names.drop(2)).asPages())))
        assertNotEquals(composed, decomposed)

        withLibrary(path) { db ->
            val created = db.write { it.importEdition(edition) }.chapters.single()
            val unchanged = db.write { it.importEdition(edition) }.chapters.single()
            val pages = db.read { it.manifestRevisions(created.chapterId) }.single().pages
            val revised = db.write { it.importEdition(swapped) }.chapters.single()

            assertEquals(names, pages.map { it.entryName })
            assertEquals(names.indices.toList(), pages.map { it.ordinal })
            assertEquals(names.size, pages.map { it.id }.toSet().size)
            assertEquals(Unchanged, unchanged.outcome)
            assertEquals(Revised, revised.outcome)
        }
    }

    @Test
    fun sourceIdsAndChapterNumbersAreStoredVerbatim() = libraryTest { path ->
        val sourceIds = listOf(
            "9007199254740993", "9007199254740992", "-9223372036854775808", "9223372036854775807",
            "007", "7", "0", "-0",
        )
        val numbers = listOf("042", "42", "42.0", "42.50", "1e3", "-0", "٤٢")
        val numbered = LocalEditionImport(
            seriesTitle = "Numbers",
            editionName = null,
            containerReference = null,
            chapters = numbers.mapIndexed { i, number -> LocalChapterImport("numbers/$i.cbz", number, null, pagesNamed("1.png")) },
        )
        withLibrary(path) { db ->
            db.write { writer ->
                sourceIds.forEachIndexed { i, id ->
                    writer.importEdition(singleChapterEdition("Source $i", "source/$i", SourceReference(id, "series/$i")))
                }
                writer.importEdition(numbered)
            }
        }

        withLibrary(path) { db ->
            val series = db.read { it.series() }
            assertEquals(sourceIds.mapIndexed { i, id -> SourceReference(id, "series/$i") }, series.mapNotNull { it.source })
            val numberedEdition = db.read { it.editions(series.last().id) }.single()
            assertEquals(numbers, db.read { it.chapters(numberedEdition.id) }.map { it.number })

            val sameSource = singleChapterEdition("Renamed", "moved/0", SourceReference(sourceIds[0], "series/0"))
            val found = db.write { it.importEdition(sameSource) }
            assertEquals(series[0].id, found.seriesId)
            assertEquals(2, db.read { it.editions(found.seriesId).size })
            assertEquals("Source 0", db.read { it.series().first().title })
        }
        withRawConnection(path) { connection ->
            assertEquals(List(sourceIds.size) { "text" }, connection.texts("SELECT typeof(source_id) FROM series WHERE source_id IS NOT NULL"))
            assertEquals(sourceIds, connection.texts("SELECT source_id FROM series WHERE source_id IS NOT NULL ORDER BY rowid"))
        }
    }

    @Test
    fun conflictingImportRollsBackEveryChangeInItsTransaction() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { writer -> SyntheticSeed.editions.forEach { writer.importEdition(it) } }
            val before = db.contents()
            val newcomer = singleChapterEdition("Newcomer", "newcomer")
            val conflicts = listOf(
                LocalEditionImport("Mixed", null, null, listOf(standard.chapters[0], collector.chapters[0])),
                LocalEditionImport("Mixed", null, collector.containerReference, listOf(standard.chapters[0])),
                LocalEditionImport("Container as file", null, null, listOf(standard.chapters[0].copy(fileReference = standard.containerReference!!))),
                LocalEditionImport("File as container", null, standard.chapters[0].fileReference, listOf(LocalChapterImport("fresh.cbz", null, null, pagesNamed("1.png")))),
                standard.copy(source = SourceReference("1", "standard")),
            )

            for (conflict in conflicts) {
                assertFailsWith<LibraryImportConflictException>(conflict.seriesTitle) {
                    db.write { writer ->
                        writer.importEdition(newcomer)
                        writer.importEdition(conflict)
                    }
                }
                assertEquals(before, db.contents(), conflict.seriesTitle)
            }
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aLostTransactionCannotWriteFurtherRows() = libraryTest { path ->
        lateinit var connection: SQLiteConnection
        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection =
                BundledSQLiteDriver().open(fileName).also { connection = it }
        }
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            val failure = runCatching {
                db.write { writer ->
                    writer.importEdition(standard)
                    // Reproduce the state after SQLite rolled back during a read.
                    connection.execSQL("ROLLBACK")
                    writer.importEdition(collector)
                }
            }.exceptionOrNull()
            assertEquals(emptyList(), db.contents())
            assertIs<IllegalStateException>(failure)
        }
    }

    @Test
    fun caughtPageInsertFailureRollsBackTheWholeWrite() = failedPageInsert("ABORT")

    @Test
    fun automaticRollbackCannotLeaveLaterImportsInAutocommitMode() = failedPageInsert("ROLLBACK")

    private fun failedPageInsert(action: String) = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(
            path,
            """
            CREATE TRIGGER refuse_page BEFORE INSERT ON page WHEN NEW.ordinal = 1
            BEGIN
                SELECT RAISE($action, 'second page refused');
            END
            """.trimIndent(),
        )
        val other = singleChapterEdition("Another title", "other")
        withLibrary(path) { db ->
            assertFailsWith<SQLiteException> {
                db.write { writer ->
                    assertFailsWith<SQLiteException> { writer.importEdition(standard) }
                    assertFailsWith<SQLiteException> { writer.importEdition(other) }
                }
            }
            assertEquals(emptyList(), db.contents())
            db.write { it.importEdition(other) }
            assertEquals(1, db.counts().chapters)
        }
    }

    @Test
    fun conflictCaughtInsideAWriteStillRollsBackItsEarlierImports() = libraryTest { path ->
        val fileAsContainer = collector.copy(containerReference = standard.chapters[0].fileReference)
        withLibrary(path) { db ->
            assertFailsWith<LibraryImportConflictException> {
                db.write { writer ->
                    writer.importEdition(standard)
                    assertFailsWith<LibraryImportConflictException> { writer.importEdition(fileAsContainer) }
                }
            }
            assertEquals(emptyList(), db.contents())
        }
    }

    @Test
    fun pagesClearedAfterTheRequestWasBuiltAreRejected() = libraryTest { path ->
        val pages = mutableListOf(LocalPageImport("1.png", 0))
        val edition = LocalEditionImport("Changed", null, null, listOf(LocalChapterImport("changed/1.cbz", "1", null, pages)))
        pages.clear()
        assertImportRejectedWithoutChanges(path, edition)
    }

    @Test
    fun chaptersClearedAfterTheRequestWasBuiltAreRejected() = libraryTest { path ->
        val chapters = mutableListOf(LocalChapterImport("changed/1.cbz", "1", null, pagesNamed("1.png")))
        val edition = LocalEditionImport("Changed", null, "changed", chapters)
        chapters.clear()
        assertImportRejectedWithoutChanges(path, edition)
    }

    @Test
    fun referenceRepeatedAfterTheRequestWasBuiltIsRejected() = libraryTest { path ->
        val chapters = mutableListOf(LocalChapterImport("changed/1.cbz", "1", null, pagesNamed("1.png")))
        val edition = LocalEditionImport("Changed", null, "changed", chapters)
        chapters += chapters[0].copy(number = "2")
        assertImportRejectedWithoutChanges(path, edition)
    }

    private suspend fun assertImportRejectedWithoutChanges(path: String, edition: LocalEditionImport) {
        withLibrary(path) { db ->
            assertFailsWith<IllegalArgumentException> { db.write { it.importEdition(edition) } }
            assertEquals(emptyList(), db.contents())
        }
    }

    @Test
    fun failureInsideAWriteRollsBackAndLeavesNothingBehind() = libraryTest { path ->
        withLibrary(path) { db ->
            assertFailsWith<IllegalStateException> {
                db.write { writer ->
                    writer.importEdition(standard)
                    error("Stop before commit")
                }
            }
            assertEquals(emptyList(), db.contents())
            assertEquals(List(5) { Created }, db.write { it.importEdition(standard) }.chapters.map { it.outcome })
        }
    }

    @Test
    fun transactionViewsCannotBeUsedAfterTheirBlock() = libraryTest { path ->
        withLibrary(path) { db ->
            val writer = db.write { it }
            val reader = db.read { it }

            assertFailsWith<IllegalStateException> { writer.importEdition(standard) }
            assertFailsWith<IllegalStateException> { reader.series() }
            assertFalse(db.read { it is LibraryWriter })
            assertEquals(emptyList(), db.contents())
        }
    }
}
