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
    internal companion object {
        /** What is kept in place of the cookies of a source signed out by [signOutUnconfirmed]. It is no cookies. */
        const val UNCONFIRMED_SIGN_OUT = "signed out, downloads not held"
    }

    /** Held while reading or writing, so no renewal is written after its session ended. */
    private val gate = Mutex()
    private val current = HashMap<SourceInstanceId, SiteSession>()

    /** Sources whose stored secret is [UNCONFIRMED_SIGN_OUT], as far as this process knows. */
    private val unconfirmed = HashSet<SourceInstanceId>()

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
        unconfirmed -= id
        current[id] = SiteSession(cookies)
    }

    /**
     * Signs [id] out and keeps, in place of its cookies, that its downloads still wait to be held for the person, for
     * when the library cannot store that now. What [id] keeps from its answers is not stored until it signs in again.
     */
    @Throws(IOException::class)
    suspend fun signOutUnconfirmed(id: SourceInstanceId) = gate.withLock {
        secrets.write(id, UNCONFIRMED_SIGN_OUT)
        unconfirmed += id
        current[id] = SiteSession(SiteCookies.None)
    }

    /**
     * Whether [id] was signed out by [signOutUnconfirmed] and its downloads are not held yet. A secret that can no longer
     * be read may be what it kept, or another account's cookies, so it counts as such.
     */
    @Throws(IOException::class)
    suspend fun isUnconfirmed(id: SourceInstanceId): Boolean = gate.withLock {
        id in unconfirmed || when (secrets.read(id)) {
            UNCONFIRMED_SIGN_OUT -> true
            null -> secrets.exists(id)
            else -> false
        }.also { if (it) unconfirmed += id }
    }

    /** Forgets that [id]'s downloads were to be held, once they are. */
    @Throws(IOException::class)
    suspend fun confirmed(id: SourceInstanceId) = gate.withLock {
        if (id in unconfirmed || secrets.read(id) == UNCONFIRMED_SIGN_OUT) secrets.delete(id)
        unconfirmed -= id
    }

    /**
     * Forgets the session of [id] and then ends its permission with [end]. When [unconfirmedKept], what
     * [signOutUnconfirmed] stored stays.
     */
    @Throws(IOException::class)
    suspend fun signOut(id: SourceInstanceId, unconfirmedKept: Boolean = false, end: suspend () -> Unit = {}) = gate.withLock {
        if (!unconfirmedKept) {
            secrets.delete(id)
            unconfirmed -= id
        }
        current[id] = SiteSession(SiteCookies.None)
        end()
    }

    /** Stores what answers changed of [session], unless it is over. */
    @Throws(IOException::class)
    suspend fun save(session: SiteSession) = gate.withLock {
        val id = current.entries.firstOrNull { it.value === session }?.key ?: return@withLock
        val cookies = session.cookies
        if (cookies == session.stored || id in unconfirmed) return@withLock
        if (cookies.isEmpty) secrets.delete(id) else secrets.write(id, cookies.encode())
        session.stored = cookies
    }
}
