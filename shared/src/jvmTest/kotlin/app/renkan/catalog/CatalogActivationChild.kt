package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.READY_TO_BE_KILLED
import app.renkan.library.storage.awaitKill
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking

/**
 * Replaces the only repository's catalog in a separate JVM for [CatalogProcessDeathTest], and waits
 * to be killed inside the transaction or after its commit. Arguments: the scenario and the library path.
 */
object CatalogActivationChild {

    const val BEFORE_COMMIT = "before-commit"
    const val AFTER_COMMIT = "after-commit"

    /** Large enough to overflow SQLite's page cache, so uncommitted pages reach the file. */
    val LARGE: SourceCatalog = (
        CatalogDecoder.decode(CatalogFixtures.store((1L..20_000L).map { extension("app.large.p$it", listOf(source(it, name = "x".repeat(100)))) }))
            as CatalogDecoding.Decoded
        ).catalog

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        val (scenario, path) = args
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        db.write { writer ->
            val id = writer.catalog.repositories().single().id
            writer.catalog.activateCatalog(writer.catalog.beginRefresh(id), LARGE, Instant.fromEpochSeconds(2))
            if (scenario == BEFORE_COMMIT) ready()
        }
        ready()
    }

    private fun ready(): Nothing {
        println(READY_TO_BE_KILLED)
        System.out.flush()
        awaitKill()
    }
}
