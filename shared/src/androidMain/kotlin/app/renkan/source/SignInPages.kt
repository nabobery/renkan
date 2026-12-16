package app.renkan.source

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import java.io.File
import java.io.IOException

/** The application, which outlives the sign-in page and waits for its answer. */
interface HasSignInPages {
    val signInPages: SignInPages
}

/** Opens [SignInActivity] for one source at a time. */
class SignInPages internal constructor(private val context: Context, private val data: WebsiteData) : SiteSignIn {
    constructor(context: Context) : this(context, InstalledWebsiteData)

    private val main = Handler(Looper.getMainLooper())
    private val requests = SignInRequests(::show, ::dismiss)

    /** The page on screen. Only used on the main thread. */
    internal var page: SignInActivity? = null

    /** The request whose page found nothing of an earlier one, so it is not cleared again when Android makes its page anew. */
    internal var cleared: String? = null

    /** Who waits for a deletion, the first for the one that runs. Only used on the main thread. */
    private val clearing = ArrayDeque<(Deletion) -> Unit>()

    /** Names the last request whose page may have kept something that is not removed yet. A later process finds it too. */
    private val mark by lazy { File(context.noBackupFilesDir, "sign-in-page") }

    /**
     * Removes what a page kept whose request was lost, also with the process. Does nothing while one
     * is open, whose page does so itself. Call on the main thread when the app starts.
     */
    fun clearLeftOver() {
        if (!requests.isOpen && mark.exists()) clear {}
    }

    /** Notes that the page of [request] is about to keep something. Returns false when that cannot be noted. */
    internal fun mark(request: SignInRequest): Boolean = try {
        mark.writeText(request.id)
        true
    } catch (_: IOException) {
        false
    }

    /**
     * Removes what any page left, then tells [then] how that went. Deleting may also take what a page
     * keeps meanwhile, so one deletion follows another, and a page opens only once its own is over.
     */
    internal fun clear(then: (Deletion) -> Unit) {
        clearing += then
        if (clearing.size == 1) clearNext()
    }

    private fun clearNext() {
        val marked = marked()
        data.delete { deletion ->
            // A page that opened meanwhile has a mark of its own.
            if (deletion == Deletion.Complete && marked == marked()) mark.delete()
            clearing.first()(deletion)
            clearing.removeFirst()
            if (clearing.isNotEmpty()) clearNext()
        }
    }

    private fun marked(): String? = try {
        mark.readText()
    } catch (_: IOException) {
        null
    }

    override suspend fun ask(source: SourceInstanceId, sites: List<SiteOrigin>): SiteCookies? = requests.ask(source, sites)

    internal fun find(id: String?): SignInRequest? = requests.find(id)

    internal fun answer(id: String, cookies: SiteCookies?) = requests.answer(id, cookies)

    private fun show(request: SignInRequest): Boolean = try {
        // Without this flag, only an activity could start it. It still opens on top of the app's own.
        context.startActivity(Intent(context, SignInActivity::class.java).putExtra(SignInActivity.REQUEST, request.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) {
        false
    }

    private fun dismiss(request: SignInRequest) {
        main.post { page?.takeIf { it.id == request.id }?.finish() }
    }
}
