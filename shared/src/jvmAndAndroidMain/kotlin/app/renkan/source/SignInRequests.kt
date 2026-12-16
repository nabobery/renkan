package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred

/** Lets the person sign in to the sites of a source on their own pages. */
fun interface SiteSignIn {
    /** Returns the cookies they ended with, or null when they left without saying that they are done. */
    suspend fun ask(source: SourceInstanceId, sites: List<SiteOrigin>): SiteCookies?
}

/** One page to sign in on. Only an answer with its [id] counts. */
class SignInRequest(val id: String, val source: SourceInstanceId, val sites: List<SiteOrigin>)

/**
 * Shows one sign-in page at a time. [show] returns whether it can be shown, and [dismiss] takes away
 * the page of a request nobody waits for any more.
 */
class SignInRequests(private val show: (SignInRequest) -> Boolean, private val dismiss: (SignInRequest) -> Unit) : SiteSignIn {
    private class Open(val request: SignInRequest) {
        val answer = CompletableDeferred<SiteCookies?>()
    }

    /** Guarded by this. */
    private var open: Open? = null

    /** The request whose page may be on screen, or null when that of [id] is over. */
    @Synchronized
    fun find(id: String?): SignInRequest? = open?.request?.takeIf { it.id == id }

    val isOpen: Boolean @Synchronized get() = open != null

    override suspend fun ask(source: SourceInstanceId, sites: List<SiteOrigin>): SiteCookies? {
        val asked = synchronized(this) {
            if (open != null) return null
            Open(SignInRequest(UUID.randomUUID().toString(), source, sites)).also { open = it }
        }
        try {
            return if (show(asked.request)) asked.answer.await() else null
        } finally {
            // Before another page can be shown, which then finds this one gone.
            if (!asked.answer.isCompleted) dismiss(asked.request)
            synchronized(this) { open = null }
        }
    }

    /** Ends the request [id] with [cookies], or without signing in when they are null. */
    @Synchronized
    fun answer(id: String, cookies: SiteCookies?) {
        open?.takeIf { it.request.id == id }?.answer?.complete(cookies)
    }
}
