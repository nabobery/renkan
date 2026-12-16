package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How one source is signed in to its sites from one sign-in to the next. Answers may renew its cookies. */
class SiteSession(cookies: SiteCookies) {
    @Volatile
    var cookies: SiteCookies = cookies
        private set

    /** What is kept of it on the device. Only [SiteSessions] changes it, one at a time. */
    @Volatile
    internal var stored: SiteCookies = cookies

    /** Whether answers changed what is not stored yet. */
    val isUnsaved: Boolean get() = cookies != stored

    fun header(site: SiteOrigin): String? = cookies.header(site)

    /** Renews the cookie [name] of [site] and its copies at [others], or removes them when [value] is null, if signing in created it. Returns whether it did. */
    @Synchronized
    fun changed(site: SiteOrigin, name: String, value: String?, others: Collection<SiteOrigin> = emptyList()): Boolean {
        val before = cookies
        cookies = before.changed(site, name, value, others)
        return cookies !== before
    }
}

/** Keeps the session of each source, on this device and encrypted as [secrets] does it. */
class SiteSessions(private val secrets: SourceSecrets) {
    /** Held while reading or writing, so no renewal is written after its session ended. */
    private val gate = Mutex()
    private val current = HashMap<SourceInstanceId, SiteSession>()

    /** The session of [id], which is empty when nobody signed in. */
    @Throws(IOException::class)
    suspend fun open(id: SourceInstanceId): SiteSession = gate.withLock { current[id] ?: stored(id).also { current[id] = it } }

    /** Whether [id] is signed in now, also when that is not stored yet. */
    @Throws(IOException::class)
    suspend fun isSignedIn(id: SourceInstanceId): Boolean = gate.withLock { !(current[id] ?: stored(id)).cookies.isEmpty }

    private suspend fun stored(id: SourceInstanceId) = SiteSession(secrets.read(id)?.let(SiteCookies::decode) ?: SiteCookies.None)

    /** Starts a session of [id] with [cookies] in place of the one before, unless [check] throws. No session ends between the two. */
    @Throws(IOException::class)
    suspend fun signIn(id: SourceInstanceId, cookies: SiteCookies, check: suspend () -> Unit = {}) = gate.withLock {
        check()
        secrets.write(id, cookies.encode())
        current[id] = SiteSession(cookies)
    }

    /** Forgets the session of [id] and then ends its permission with [end]. */
    @Throws(IOException::class)
    suspend fun signOut(id: SourceInstanceId, end: suspend () -> Unit = {}) = gate.withLock {
        secrets.delete(id)
        current[id] = SiteSession(SiteCookies.None)
        end()
    }

    /** Stores what answers changed of [session], unless it is over. */
    @Throws(IOException::class)
    suspend fun save(session: SiteSession) = gate.withLock {
        val id = current.entries.firstOrNull { it.value === session }?.key ?: return@withLock
        val cookies = session.cookies
        if (cookies == session.stored) return@withLock
        if (cookies.isEmpty) secrets.delete(id) else secrets.write(id, cookies.encode())
        session.stored = cookies
    }
}
