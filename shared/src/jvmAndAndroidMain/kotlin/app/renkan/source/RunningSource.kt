package app.renkan.source

import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.index.RemotePageImage
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceServer

/** Where a source's requests may go, and what only Renkan adds to them. */
internal sealed interface SourceAccess {
    /** Whether the requests of this start are still made as the account it started as. */
    val current: Boolean get() = true

    /** The person's own [server], signing in with [secret] in the header named [header]. */
    class Server(val server: SourceServer, val header: String, val secret: String) : SourceAccess {
        override fun toString() = "Server($server)"
    }

    /**
     * The websites the person let a source use, with the cookies of [session], for one start of it.
     * [requests] hears what was refused. [renewed] is called after an answer changed a cookie and must not wait.
     */
    class Sites(origins: Set<SiteOrigin>, val session: SiteSession, val requests: SiteRequests, private val renewed: () -> Unit = {}) : SourceAccess {
        private var ended = false
        private val startedAs = session.token

        /** False once an answer took the account away, since what the source found as it may stay in it. */
        override val current: Boolean get() = session.token == startedAs

        @Volatile
        var origins: Set<SiteOrigin> = origins
            private set

        /** Lets the source use [site] as well, also while it runs. */
        @Synchronized
        fun approve(site: SiteOrigin) {
            origins = origins + site
        }

        @Synchronized
        fun remove(site: SiteOrigin) {
            origins = origins - site
        }

        /**
         * Renews the cookie [name] of [site], or removes it when [value] is null, unless the source may
         * no longer use the site or ended. So are its copies at other sites the source may use, where
         * the cookie [covers] them. Returns whether it did.
         */
        @Synchronized
        fun renew(site: SiteOrigin, name: String, value: String?, covers: (SiteOrigin) -> Boolean = { false }): Boolean =
            (!ended && site in origins && session.changed(site, name, value, origins.filter(covers))).also { if (it) renewed() }

        /** Lets no answer to this start change a cookie from now on. */
        @Synchronized
        fun end() {
            ended = true
        }

        override fun toString() = "Sites($origins)"
    }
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
