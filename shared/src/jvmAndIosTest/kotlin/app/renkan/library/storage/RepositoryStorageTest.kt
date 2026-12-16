package app.renkan.library.storage

import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceId
import app.renkan.catalog.Tweak
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class RepositoryStorageTest {

    private val address = "https://one.example/index.pb"
    private val monday = Instant.fromEpochMilliseconds(1_700_000_000_000)
    private val tuesday = Instant.fromEpochMilliseconds(1_700_086_400_000)

    private fun decode(index: ByteArray): SourceCatalog = assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog

    private val first = decode(CatalogFixtures.sample)
    private val second = decode(CatalogFixtures.store(listOf(extension("app.example.two", listOf(source(-21), source(99))))))

    private suspend fun LibraryDatabase.activate(id: RepositoryId, catalog: SourceCatalog, at: Instant = monday) =
        write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), catalog, at) }

    /** IDs at the signed limits, next to each other above 2^53, and 0, in an order no sort would give. */
    private val awkwardIds = listOf(
        9_007_199_254_740_993L, Long.MIN_VALUE, 9_007_199_254_740_992L, Long.MAX_VALUE, 0L, -1L, 9_007_199_254_740_994L, Long.MAX_VALUE - 1, 7L,
    )

    @Test
    fun catalogIsReadBackExactlyAfterReopening() = libraryTest { path ->
        val awkward = decode(
            CatalogFixtures.store(
                listOf(
                    extension("z.last", awkwardIds.take(5).map { source(it, mirrors = listOf("https://b.example", "https://a.example", "https://b.example", "https://a.example")) }, library = "1.7", contentWarning = 9),
                    extension("a.first", awkwardIds.drop(5).map { source(it, name = "", language = "", homeUrl = "", message = "") }, contentWarning = 0, versionCode = Long.MIN_VALUE),
                    extension("m.middle", emptyList(), name = "∞ \uD83D\uDE00 007", jarUrl = null),
                ),
                tweak = Tweak { text(5, "https://one.example/icon.png") },
            ),
        )
        val id = withLibrary(path) { db -> db.write { it.catalog.addRepository(address) }.also { db.activate(it, awkward) } }

        withLibrary(path) { db ->
            val stored = db.read { it.catalog.catalog(id) }
            assertEquals(awkward, stored)
            assertEquals(awkwardIds.map { it.toString() }, stored?.sources?.map { it.id.toString() })
            assertEquals(awkwardIds.map(::SourceId), stored?.sources?.map { SourceId.parse(it.id.toString()) })
            val record = db.read { it.catalog.repositories() }.single()
            assertEquals(listOf<Any?>(id, address, true, 1L, 3, 9, monday, null), record.run { listOf(this.id, this.address, enabled, snapshot, packageCount, sourceCount, refreshedAt, failure) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun anotherCatalogReplacesTheWholeFirstOne() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            db.activate(id, second, tuesday)

            assertEquals(second, db.read { it.catalog.catalog(id) })
            assertEquals(tuesday, db.read { it.catalog.repository(id) }?.refreshedAt)
        }
        withRawConnection(path) { assertEquals(0, it.long("SELECT count(*) FROM catalog_source_mirror")) }
    }

    @Test
    fun repositoriesMayPublishTheSamePackagesAndSources() = libraryTest { path ->
        withLibrary(path) { db ->
            val one = db.write { it.catalog.addRepository(address) }
            val two = db.write { it.catalog.addRepository("https://two.example/index.pb") }
            db.activate(one, first)
            db.activate(two, first)
            db.write { it.catalog.removeRepository(one) }

            assertEquals(first, db.read { it.catalog.catalog(two) })
            assertNull(db.read { it.catalog.catalog(one) })
        }
    }

    @Test
    fun onlyRepositoriesThatAreOnAreFoundByWhatTheyListNow() = libraryTest { path ->
        withLibrary(path) { db ->
            suspend fun listing(name: String) = db.read { it.catalog.repositoriesListing(name) }.map { it.id }
            val one = db.write { it.catalog.addRepository(address) }
            val two = db.write { it.catalog.addRepository("https://two.example/index.pb") }
            db.activate(two, first)
            db.activate(one, first)
            assertEquals(listOf(one, two), listing("app.example.one"))

            db.activate(one, second)
            assertEquals(listOf(two), listing("app.example.one"))
            db.write { it.catalog.setRepositoryEnabled(two, false) }
            assertEquals(emptyList(), listing("app.example.one"))
            assertEquals(listOf(one), listing("app.example.two"))
        }
    }

    @Test
    fun failureKeepsTheCatalogAndIsRememberedUntilASuccess() = libraryTest { path ->
        val id = withLibrary(path) { db ->
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            db.write { it.catalog.recordRefreshFailure(it.catalog.beginRefresh(id), RefreshProblem.InvalidIndex, tuesday) }
            id
        }
        withLibrary(path) { db ->
            val record = db.read { it.catalog.repository(id) }
            assertEquals(RepositoryFailure(RefreshProblem.InvalidIndex, tuesday), record?.failure)
            assertEquals(monday, record?.refreshedAt)
            assertEquals(first, db.read { it.catalog.catalog(id) })

            db.activate(id, second, tuesday)
            assertNull(db.read { it.catalog.repository(id) }?.failure)
        }
    }

    @Test
    fun ticketEndsWhenTheRepositoryMovesOn() = libraryTest { path ->
        val endings = mapOf<String, (RepositoryWriter, RepositoryId, RefreshTicket) -> Unit>(
            "another refresh began" to { writer, id, _ -> writer.beginRefresh(id) },
            "this refresh already published" to { writer, _, ticket -> writer.activateCatalog(ticket, second, monday) },
            "this refresh already failed" to { writer, _, ticket -> writer.recordRefreshFailure(ticket, RefreshProblem.TimedOut, monday) },
            "disabled" to { writer, id, _ -> writer.setRepositoryEnabled(id, false) },
            "disabled and enabled again" to { writer, id, _ ->
                writer.setRepositoryEnabled(id, false)
                writer.setRepositoryEnabled(id, true)
            },
            "removed" to { writer, id, _ -> writer.removeRepository(id) },
            "removed and added again" to { writer, id, _ ->
                writer.removeRepository(id)
                assertNotEquals(id, writer.addRepository(address))
            },
        )
        for ((case, end) in endings) {
            withLibrary(path) { db ->
                val id = db.write { it.catalog.addRepository(address) }
                val ticket = db.write { it.catalog.beginRefresh(id) }
                db.write { end(it.catalog, id, ticket) }
                val before = db.read { reader -> reader.catalog.repositories().map { it to reader.catalog.catalog(it.id) } }

                assertFailsWith<LibraryStaleStateException>(case) { db.write { it.catalog.activateCatalog(ticket, first, tuesday) } }
                assertFailsWith<LibraryStaleStateException>(case) { db.write { it.catalog.recordRefreshFailure(ticket, RefreshProblem.Refused, tuesday) } }

                assertEquals(before, db.read { reader -> reader.catalog.repositories().map { it to reader.catalog.catalog(it.id) } }, case)
                db.write { writer -> writer.catalog.repositories().forEach { writer.catalog.removeRepository(it.id) } }
            }
        }
    }

    @Test
    fun staleWriteRollsBackEvenWhenItsBlockGoesOn() = libraryTest { path ->
        val missing = RepositoryId("missing")
        val writes = mapOf<String, (RepositoryWriter) -> Unit>(
            "begin" to { it.beginRefresh(missing) },
            "fail" to { it.recordRefreshFailure(RefreshTicket(missing, 1, 0), RefreshProblem.Refused, monday) },
            "enable" to { it.setRepositoryEnabled(missing, true) },
            "approve" to { it.approveOrigin(missing, "https://other.example") },
        )
        withLibrary(path) { db ->
            for ((case, write) in writes) {
                assertFailsWith<LibraryStaleStateException>(case) {
                    db.write { writer ->
                        writer.catalog.addRepository(address)
                        runCatching { write(writer.catalog) }
                    }
                }
                assertEquals(emptyList(), db.read { it.catalog.repositories() }, case)
            }
        }
    }

    @Test
    fun catalogThatCannotBeStoredLeavesTheEarlierOneWhole() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            // The decoder rejects such a catalog, so only the constraint at the last source stops it here.
            val broken = second.copy(packages = second.packages + second.packages.single().copy(packageName = "app.example.three"))
            val before = db.read { it.catalog.repository(id) }

            assertFailsWith<androidx.sqlite.SQLiteException> { db.activate(id, broken, tuesday) }
            // Not even a caller that goes on after the failure commits half of it.
            assertFailsWith<androidx.sqlite.SQLiteException> {
                db.write { writer -> runCatching { writer.catalog.activateCatalog(writer.catalog.beginRefresh(id), broken, tuesday) } }
            }

            assertEquals(before, db.read { it.catalog.repository(id) })
            assertEquals(first, db.read { it.catalog.catalog(id) })
        }
    }

    @Test
    fun disabledRepositoryKeepsItsCatalogAndIsNotRefreshed() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            db.write { it.catalog.setRepositoryEnabled(id, false) }

            assertFailsWith<LibraryStaleStateException> { db.write { it.catalog.beginRefresh(id) } }
            assertEquals(false, db.read { it.catalog.repository(id) }?.enabled)
            assertEquals(first, db.read { it.catalog.catalog(id) })
        }
    }

    @Test
    fun removingARepositoryLeavesTheLibraryAloneAndNothingOfItsOwn() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.importEdition(SyntheticSeed.standard) }
            val library = db.contents()
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            db.write { it.catalog.approveOrigin(id, "https://other.example") }
            assertEquals(setOf("https://other.example"), db.read { it.catalog.approvedOrigins(id) })

            db.write { it.catalog.removeRepository(id) }

            assertEquals(library, db.contents())
            assertFailsWith<LibraryStaleStateException> { db.write { it.catalog.approveOrigin(id, "https://other.example") } }
        }
        withRawConnection(path) { connection ->
            for (table in listOf("source_repository", "repository_approved_origin", "catalog_package", "catalog_source", "catalog_source_mirror")) {
                assertEquals(0, connection.long("SELECT count(*) FROM $table"), table)
            }
        }
    }

    @Test
    fun oneAddressIsAddedOnce() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.catalog.addRepository(address) }
            assertFailsWith<RepositoryExistsException> { db.write { it.catalog.addRepository(address) } }
        }
    }

    @Test
    fun choicesSurviveReopeningAndRemovingRepositories() = libraryTest { path ->
        val choices = ContentChoices(languages = setOf("en", "", "pt-BR"), content = setOf(ContentKind.Mixed, ContentKind.Unrecognized))
        withLibrary(path) { db ->
            assertEquals(ContentChoices(), db.read { it.catalog.contentChoices() })
            db.write { it.catalog.setContentChoices(ContentChoices(setOf("ja"), setOf(ContentKind.Nsfw))) }
            db.write { it.catalog.setContentChoices(choices) }
            val id = db.write { it.catalog.addRepository(address) }
            db.activate(id, first)
            db.write { it.catalog.removeRepository(id) }
        }
        assertEquals(choices, withLibrary(path) { db -> db.read { it.catalog.contentChoices() } })
    }
}
