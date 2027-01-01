package app.renkan.source

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * How one source is signed in to its sites from one sign-in to the next, as the account [token]. Answers may renew its
 * cookies, which keeps the account, and once they removed every cookie it has none.
 */
class SiteSession(cookies: SiteCookies, token: AccountToken = AccountToken.None) {
    /** Its cookies and the account they sign in as, which change together. */
    @Volatile
    private var current = SiteCookies.Stored(cookies, if (cookies.isEmpty) AccountToken.None else token)

    val cookies: SiteCookies get() = current.cookies

    /** The account its requests are made as: [AccountToken.None] while it has no cookie. */
    val token: AccountToken get() = current.token

    /** What is kept of it on the device. Only [SiteSessions] changes it, one at a time. */
    @Volatile
    internal var stored: SiteCookies.Stored = current

    /** Whether answers changed what is not stored yet. */
    val isUnsaved: Boolean get() = now() != stored

    /** Whether answers took the account away and that is not stored yet, so a restart would go on as the one before. */
    val isTokenUnsaved: Boolean get() = token != stored.token

    fun header(site: SiteOrigin): String? = cookies.header(site)

    /** Its cookies and account at once. */
    internal fun now(): SiteCookies.Stored = current

    /**
     * Renews the cookie [name] of [site] and its copies at [others], or removes them when [value] is null, if signing in
     * created it. Returns whether it did. Once no cookie is left the session has no account, before any request goes
     * without one.
     */
    @Synchronized
    fun changed(site: SiteOrigin, name: String, value: String?, others: Collection<SiteOrigin> = emptyList()): Boolean {
        val before = current
        val after = before.cookies.changed(site, name, value, others)
        if (after === before.cookies) return false
        current = SiteCookies.Stored(after, if (after.isEmpty) AccountToken.None else before.token)
        return true
    }
}

/** Keeps the session of each source, on this device and encrypted as [secrets] does it. */
class SiteSessions(private val secrets: SourceSecrets) {
    /** Held while reading or writing, so no renewal is written after its session ended. */
    private val gate = Mutex()
    /** Written only while holding [gate], and read without it by [known]. */
    private val current = ConcurrentHashMap<SourceInstanceId, SiteSession>()

    /** The session of [id], which is empty and has no account when nobody signed in or what was kept cannot be read. */
    @Throws(IOException::class)
    suspend fun open(id: SourceInstanceId): SiteSession = gate.withLock { current[id] ?: stored(id).also { current[id] = it } }

    /** The session of [id] once one was opened or begun, without waiting for what is being stored. */
    fun known(id: SourceInstanceId): SiteSession? = current[id]

    /** Whether [id] is signed in now, also when that is not stored yet. */
    @Throws(IOException::class)
    suspend fun isSignedIn(id: SourceInstanceId): Boolean = gate.withLock { !(current[id] ?: stored(id)).cookies.isEmpty }

    private suspend fun stored(id: SourceInstanceId): SiteSession {
        val stored = secrets.read(id)?.let(SiteCookies::decodeStored)
        return SiteSession(stored?.cookies ?: SiteCookies.None, stored?.token ?: AccountToken.None)
    }

    /**
     * Starts a session of [id] with [cookies], as a new account, in place of the one before, unless [check] throws, and
     * returns that account. No session ends between the two. The cookies and the account are stored in one write.
     */
    @Throws(IOException::class)
    suspend fun signIn(id: SourceInstanceId, cookies: SiteCookies, check: suspend () -> Unit = {}): AccountToken = gate.withLock {
        check()
        val token = AccountToken.random()
        secrets.write(id, cookies.encode(token))
        current[id] = SiteSession(cookies, token)
        token
    }

    /** Forgets the session of [id], which then has no account, and then ends its permission with [end]. */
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
        val now = session.now()
        if (now == session.stored) return@withLock
        if (now.cookies.isEmpty) secrets.delete(id) else secrets.write(id, now.cookies.encode(now.token))
        session.stored = now
    }
}
