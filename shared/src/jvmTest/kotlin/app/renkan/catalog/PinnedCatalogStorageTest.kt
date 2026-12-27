package app.renkan.catalog

import app.renkan.library.storage.integrityProblems
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.texts
import app.renkan.library.storage.withLibrary
import app.renkan.library.storage.withRawConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.measureTimedValue

/** Stores the published index [PinnedCatalogTest] describes, when its bytes are supplied, and reads it from the reopened file. */
class PinnedCatalogStorageTest {

    @Test
    fun everyExactSourceIdSurvivesStorageReopeningAndText() = libraryTest { path ->
        val (compressed, expectedIds, pin) = PinnedCatalog.supplied() ?: return@libraryTest
        val catalog = assertIs<CatalogDecoding.Decoded>(CompressedCatalog.decode(compressed)).catalog

        val (id, stored) = withLibrary(path) { db ->
            val id = db.write { it.catalog.addRepository("https://repo.example/index.pb") }
            // Twice, so the second replaces a catalog of the same size.
            repeat(2) { _ -> db.write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), catalog, Clock.System.now()) } }
            id to measureTimedValue { db.write { it.catalog.activateCatalog(it.catalog.beginRefresh(id), catalog, Clock.System.now()) } }.duration
        }
        val (reopened, loaded) = withLibrary(path) { db -> measureTimedValue { db.read { it.catalog.catalog(id) } } }

        assertEquals(catalog, reopened)
        assertEquals(pin.packages, reopened?.packages?.size)
        assertEquals(pin.sources, reopened?.sources?.size)
        assertEquals(expectedIds, reopened?.sources?.map { it.id.toString() })
        assertEquals<List<SourceId?>?>(reopened?.sources?.map { it.id }, expectedIds.map(SourceId::parse))
        // SQLite's own decimal text, without this app's reading of the column.
        assertEquals(
            expectedIds,
            withRawConnection(path) { it.texts("SELECT CAST(source_id AS TEXT) FROM catalog_source ORDER BY package_position, position") },
        )
        assertEquals(emptyList(), integrityProblems(path))
        println("Pinned catalog stored: ${expectedIds.size} IDs matched in order after reopening, replaced in $stored, read in $loaded")
    }
}
