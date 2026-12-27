package app.renkan.library.storage

import app.renkan.activation.PackageApproval
import app.renkan.activation.Sha256
import app.renkan.catalog.CatalogDecoder
import app.renkan.catalog.CatalogDecoding
import app.renkan.catalog.CatalogFixtures
import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Instant

/** Which sites a person let a website source use. */
class SiteOriginStorageTest {
    private val packageName = "app.example.site"
    private val signer = Sha256("ab".repeat(32))
    private val site = SiteOrigin.of("https://manga.example")!!
    private val images = SiteOrigin.of("https://img.manga.example")!!

    private fun LibraryWriter.origin(): SourceOrigin {
        val id = catalog.addRepository("https://one.example/index.pb")
        val index = CatalogFixtures.store(listOf(extension(packageName, listOf(source(7)), versionCode = 1)), signingKey = signer.hex)
        catalog.activateCatalog(catalog.beginRefresh(id), assertIs<CatalogDecoding.Decoded>(CatalogDecoder.decode(index)).catalog, Instant.fromEpochSeconds(1))
        val version = PackageApproval(id, packageName, signer, 1, Sha256("1".padStart(64, '0')), PackageFormat.Apk)
        activation.startProbe(version, checkNotNull(catalog.repository(id)).snapshot)
        activation.activate(version)
        return SourceOrigin(id, signer)
    }

    private fun LibraryWriter.add(origin: SourceOrigin, sites: Set<SiteOrigin>, profile: SourceProfileId = SourceProfileId.Default, server: SourceServer? = null) =
        remote.addSource(SourceConfiguration(packageName, SourceId(7), server, profile), origin, SourceLabels("Site", "en"), sites)

    private suspend fun LibraryDatabase.sites(id: SourceInstanceId) = read { it.remote.siteOrigins(id) }
    private suspend fun LibraryDatabase.connection(id: SourceInstanceId) = read { it.remote.sourceTicket(id).connection }

    @Test
    fun sitesApprovedAtSetUpAndLaterSurviveReopeningAndAreKeptOnce() = libraryTest { path ->
        val id = withLibrary(path) { db ->
            val id = db.write { it.add(it.origin(), setOf(site)) }
            repeat(2) { db.write { writer -> writer.remote.approveSite(id, images) } }
            id
        }
        withLibrary(path) { db -> assertEquals(setOf(site, images), db.sites(id)) }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun approvingKeepsWhatIsRunningAndTakingAnApprovalBackEndsIt() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.add(it.origin(), setOf(site)) }
            val connection = db.connection(id)
            db.write { it.remote.approveSite(id, images) }
            assertEquals(connection, db.connection(id))
            db.write { it.remote.removeSite(id, images) }
            assertNotEquals(connection, db.connection(id))
            assertEquals(setOf(site), db.sites(id))
            val later = db.connection(id)
            db.write { it.remote.removeSite(id, images) }
            assertEquals(later, db.connection(id))
        }
    }

    @Test
    fun profilesOfOneSourceHaveTheirOwnApprovals() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            val first = db.write { it.add(origin, setOf(site)) }
            val second = db.write { it.add(origin, setOf(site), SourceProfileId("second")) }
            db.write { it.remote.approveSite(first, images) }
            assertEquals(setOf(site), db.sites(second))
        }
    }

    @Test
    fun sourceOnAServerOfThePersonHasNoSites() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            val server = SourceServer.parse("https://library.example")
            assertFailsWith<IllegalArgumentException> { db.write { it.add(origin, setOf(site), server = server) } }
            val id = db.write { it.add(origin, emptySet(), server = server) }
            assertFailsWith<IllegalArgumentException> { db.write { it.remote.approveSite(id, site) } }
            assertEquals(emptySet(), db.sites(id))
        }
    }

    @Test
    fun refusedSetUpStoresNoApproval() = libraryTest { path ->
        withLibrary(path) { db ->
            val origin = db.write { it.origin() }
            val id = db.write { it.add(origin, setOf(site)) }
            assertFailsWith<SourceInstanceExistsException> { db.write { it.add(origin, setOf(images)) } }
            assertEquals(setOf(site), db.sites(id))
        }
    }

    @Test
    fun sourceUsesABoundedNumberOfSites() = libraryTest { path ->
        withLibrary(path) { db ->
            val id = db.write { it.add(it.origin(), setOf(site)) }
            db.write { writer -> repeat(MAX_SITES - 1) { writer.remote.approveSite(id, SiteOrigin.of("https://h$it.example")!!) } }
            assertFailsWith<IllegalArgumentException> { db.write { it.remote.approveSite(id, images) } }
            assertEquals(MAX_SITES, db.sites(id).size)
        }
    }
}
