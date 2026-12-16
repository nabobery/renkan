package app.renkan.catalog

import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.killChildWhenReady
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import kotlin.io.path.Path
import kotlin.io.path.fileSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Kills a real child JVM while it replaces a catalog, then reopens the library in this JVM. */
class CatalogProcessDeathTest {

    private val kept = assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(CatalogFixtures.sample)).catalog

    private fun killDuring(scenario: String, expected: SourceCatalog, refreshedAt: Instant) = libraryTest { path ->
        val id = withLibrary(path) { db ->
            db.write { writer ->
                writer.catalog.addRepository("https://one.example/index.pb")
                    .also { writer.catalog.activateCatalog(writer.catalog.beginRefresh(it), kept, Instant.fromEpochSeconds(1)) }
            }
        }
        val size = Path(path).fileSize()

        killChildWhenReady(CatalogActivationChild::class.java, scenario, path)

        assertTrue(Path(path).fileSize() > size, "The larger catalog should have reached the library file")
        withLibrary(path) { db ->
            assertEquals(expected, db.read { it.catalog.catalog(id) })
            assertEquals(refreshedAt, db.read { it.catalog.repository(id) }?.refreshedAt)
            // The interrupted refresh holds nothing back.
            db.write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), kept, Instant.fromEpochSeconds(3)) }
            assertEquals(kept, db.read { it.catalog.catalog(id) })
            assertEquals(Instant.fromEpochSeconds(3), db.read { it.catalog.repository(id) }?.refreshedAt)
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun killedBeforeTheCommitKeepsTheLastCatalogWhole() = killDuring(CatalogActivationChild.BEFORE_COMMIT, kept, Instant.fromEpochSeconds(1))

    @Test
    fun killedAfterTheCommitKeepsTheNewCatalogWhole() = killDuring(CatalogActivationChild.AFTER_COMMIT, CatalogActivationChild.LARGE, Instant.fromEpochSeconds(2))
}
