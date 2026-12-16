package app.renkan.source

import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.index.RemotePageImage
import app.renkan.library.storage.SourceServer

/** How Renkan signs in to [server]: with [secret] in the header named [header]. */
internal class SourceAccess(val server: SourceServer, val header: String, val secret: String) {
    override fun toString() = "SourceAccess($server)"
}

/**
 * What starts one source: its package's [code], and the [settings] it finds, by key. None of them is
 * a secret, since the extension's process reads them. [access] stays with Renkan.
 */
internal class SourceStart(val code: PackageCode, val sourceId: SourceId, val settings: Map<String, String>, val access: SourceAccess)

/**
 * A source that runs where it can reach nothing of Renkan's. Every call throws [SourceFailure] when
 * the source does not answer, and cancelling one returns at once, also while its server stalls.
 */
internal interface RunningSource {
    suspend fun abilities(): SourceAbilities
    suspend fun titles(query: SourceQuery, page: Int): ListedTitles
    suspend fun chapters(title: ListedTitle): ListedChapters
    suspend fun pages(chapter: ListedChapter): List<SourcePage>
    suspend fun image(page: SourcePage): RemotePageImage

    /** The image at [address], which the source named as a title's cover. */
    suspend fun cover(address: String): RemotePageImage

    /** Whether it ended by itself, so nothing it is asked will be answered. */
    val ended: Boolean

    /** Ends it and everything its code still does. Returns once that is so, or can be waited for no longer. */
    suspend fun end()
}

internal fun interface SourceRunner {
    suspend fun start(start: SourceStart): RunningSource
}
