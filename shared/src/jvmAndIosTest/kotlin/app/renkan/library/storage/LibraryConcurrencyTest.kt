package app.renkan.library.storage

import androidx.sqlite.SQLiteException
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.ChapterImportOutcome.Created
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

@OptIn(ExperimentalAtomicApi::class)
class LibraryConcurrencyTest {

    @Test
    fun concurrentWritesRunOneAtATime() = libraryTest { path ->
        val active = AtomicInt(0)
        val overlaps = AtomicInt(0)
        withLibrary(path) { db ->
            val results = coroutineScope {
                (1..16).map { i ->
                    async(Dispatchers.Default) {
                        db.write { writer ->
                            if (active.incrementAndFetch() != 1) overlaps.incrementAndFetch()
                            writer.importEdition(singleChapterEdition("Series $i", "concurrent/$i")).also {
                                active.decrementAndFetch()
                            }
                        }
                    }
                }.awaitAll()
            }

            assertEquals(0, overlaps.load())
            assertEquals(16, results.map { it.seriesId }.toSet().size)
            assertEquals(16, db.counts().series)
        }
    }

    @Test
    fun concurrentImportsOfTheSameSeedCreateOneCopy() = libraryTest { path ->
        withLibrary(path) { db ->
            val results = coroutineScope {
                (1..8).map {
                    async(Dispatchers.Default) {
                        db.write { writer -> SyntheticSeed.editions.map(writer::importEdition) }
                    }
                }.awaitAll()
            }

            assertEquals(1, results.map { result -> result.map { it.editionId } }.toSet().size)
            assertEquals(1, results.count { result -> result.all { edition -> edition.chapters.all { it.outcome == Created } } })
            assertEquals(LibraryCounts(series = 2, editions = 2, chapters = 8, pages = 23, bindings = 10), db.counts())
        }
    }

    @Test
    fun commitBlockedByAnotherReaderRollsBackAndLeavesTheStoreUsable() = libraryTest { path ->
        withLibrary(path) { db ->
            val reader = BundledSQLiteDriver().open(path)
            try {
                assertEquals(0, reader.long("PRAGMA busy_timeout"))
                reader.execSQL("BEGIN")
                reader.long("SELECT count(*) FROM series")

                assertFailsWith<SQLiteException> { db.write { it.importEdition(SyntheticSeed.standard) } }
            } finally {
                reader.close()
            }
            assertEquals(emptyList(), db.contents())
            assertEquals(List(5) { Created }, db.write { it.importEdition(SyntheticSeed.standard) }.chapters.map { it.outcome })
        }
    }

    @Test
    fun closeLetsQueuedWorkFinishOrFailAndRejectsLaterCalls() = libraryTest { path ->
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val outcomes = coroutineScope {
            val writes = (1..8).map { i ->
                async(Dispatchers.Default) {
                    runCatching { db.write { it.importEdition(singleChapterEdition("Queued $i", "queued/$i")) } }
                }
            }
            db.close()
            writes.awaitAll()
        }

        outcomes.mapNotNull { it.exceptionOrNull() }.forEach { assertIs<IllegalStateException>(it) }
        assertFailsWith<IllegalStateException> { db.write {} }
        assertFailsWith<IllegalStateException> { db.read {} }
        db.close()
        assertEquals(outcomes.count { it.isSuccess }, withLibrary(path) { it.counts() }.series)
    }
}
