package app.renkan.source

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId

/** The application, which outlives the sign-in page and waits for its answer. */
interface HasSignInPages {
    val signInPages: SignInPages
}

/** Opens [SignInActivity] for one source at a time. */
class SignInPages(private val context: Context) : SiteSignIn {
    private val main = Handler(Looper.getMainLooper())
    private val requests = SignInRequests(::show, ::dismiss)

    /** The page on screen. Only used on the main thread. */
    internal var page: SignInActivity? = null

    /** The request whose page found nothing of an earlier one, so it is not cleared again when Android makes its page anew. */
    internal var cleared: String? = null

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
