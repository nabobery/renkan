package app.renkan.source

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import app.renkan.library.storage.SiteOrigin
import app.renkan.shared.R

/**
 * Shows the pages of the sites one source may use, so the person can sign in there themselves. Only
 * Done takes the cookies of those sites. Every other way out of it is no sign-in. What the pages
 * keep is removed before the first one opens and after the last.
 *
 * Pages get a browser's scripts and storage and nothing of Renkan's. The window leads only to the
 * allowed sites, while a page may show images and the like from others, as in any browser. Android
 * says too late that a site passes a form on to another with 307 or 308: the other gets the form,
 * which the first one had, and is hidden as soon as Android tells.
 */
class SignInActivity : Activity() {
    internal val id: String? get() = intent.getStringExtra(REQUEST)
    private val pages: SignInPages get() = (application as HasSignInPages).signInPages
    private var request: SignInRequest? = null
    private var ended = false

    internal var web: WebView? = null
        private set
    internal lateinit var shownSite: TextView
        private set
    internal lateinit var caution: TextView
        private set
    internal lateinit var notice: TextView
        private set
    internal lateinit var done: Button
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android may restore this page after the process that asked for it ended.
        val request = pages.find(id) ?: run {
            pages.clearLeftOver()
            return finish()
        }
        this.request = request
        pages.page = this
        title = "Sign in"
        setContentView(controls(request.sites))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES) {
            val dark = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(dark, dark)
        }
        if (WebView.getCurrentWebViewPackage() == null) return tell("This device has no web view to show the page with.")
        if (pages.cleared == request.id) return open(request)
        pages.clear { deletion ->
            if (ended || isDestroyed) return@clear
            when (deletion) {
                Deletion.Complete -> {
                    pages.cleared = request.id
                    open(request)
                }
                Deletion.Incomplete -> tell("Renkan couldn't remove what an earlier sign-in left, so it doesn't open the page.")
                Deletion.Unsupported -> tell("This device's web view is too old for Renkan to remove everything a sign-in leaves, so it doesn't open the page. Update Android System WebView or Chrome in your app store, then try again.")
            }
        }
    }

    private fun controls(sites: List<SiteOrigin>): View {
        shownSite = TextView(this).apply {
            text = sites.first().address
        }
        caution = TextView(this).apply {
            text = CAUTION
        }
        notice = TextView(this).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        done = Button(this).apply {
            setText(R.string.sign_in_done)
            isEnabled = false
            setOnClickListener { end(SiteCookies.signedIn(sites.associateWith { CookieManager.getInstance().getCookie("${it.address}/") })) }
        }
        val space = (resources.displayMetrics.density * 12).toInt()
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(space, 0, space, 0)
            addView(Button(context).apply { setText(R.string.sign_in_cancel); setOnClickListener { finish() } })
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            if (sites.size > 1) addView(Button(context).apply { setText(R.string.sign_in_other_site); setOnClickListener { choose(it, sites) } })
            addView(done)
        }
        // All of the address is shown, on lines of its own, since it tells the person whom they give a password to.
        for (line in listOf(shownSite, caution, notice)) line.setPadding(space, 0, space, space)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(shownSite)
            addView(caution)
            addView(notice)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val covered = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                    view.setPadding(covered.left, covered.top, covered.right, covered.bottom)
                    WindowInsets.CONSUMED
                }
            }
        }
    }

    private fun choose(anchor: View, sites: List<SiteOrigin>) = PopupMenu(this, anchor).apply {
        for (site in sites) menu.add(site.address).setOnMenuItemClickListener { web?.loadUrl("${site.address}/"); true }
    }.show()

    private fun open(request: SignInRequest) {
        if (!pages.mark(request)) return tell("This device has no room to open the page safely.")
        // A worker would go on without the page. None can start when its script is not loaded.
        ServiceWorkerController.getInstance().serviceWorkerWebSettings.blockNetworkLoads = true
        val view = WebView(this)
        web = view
        view.restrict()
        view.webViewClient = Pages(request.sites.toSet())
        (done.parent.parent as LinearLayout).addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        done.isEnabled = true
        view.loadUrl("${request.sites.first().address}/")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun WebView.restrict() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) = callback.invoke(origin, false, false)
        }
    }

    private inner class Pages(private val allowed: Set<SiteOrigin>) : WebViewClient() {
        private var last = "${allowed.first().address}/"

        /** The page a refusal was told on. Android may say only afterwards that it started, which does not take the notice away. */
        private var toldOn: String? = null

        private fun site(url: String): SiteOrigin? = SiteOrigin.of(url, allowLoopback = true)?.takeIf { it in allowed }

        // Links, scripts and redirects come here. A form that posts does not.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val refused = request.isForMainFrame && site(request.url.toString()) == null
            if (refused) refuse(view, request.url.toString())
            return refused
        }

        // Called on another thread, for posts too but not for where a redirect leads. A post that is passed on only shows in onPageStarted.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            if (!request.isForMainFrame || site(url) != null) return null
            runOnUiThread { if (web === view) { view.stopLoading(); refuse(view, url) } }
            return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArray(0).inputStream())
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            val site = site(url)
            if (site != null) {
                last = url
                shownSite.text = site.address
                view.visibility = View.VISIBLE
                if (url != toldOn) notice.visibility = View.GONE
                toldOn = null
            } else if (url != "about:blank") {
                view.visibility = View.INVISIBLE
                view.stopLoading()
                tellRefused(url)
                toldOn = last
                view.loadUrl(last)
            }
        }

        private fun refuse(view: WebView, url: String) {
            tellRefused(url)
            toldOn = view.url
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            finish()
            return true
        }
    }

    private fun tellRefused(url: String) {
        val site = SiteOrigin.of(url)
        tell(if (site == null) "This page leads to an address that isn't a website Renkan can open." else "This page leads to ${site.address}, which this source may not use. Renkan offers to allow a site only when the source itself asks for it, so you may not be able to sign in here.")
    }

    private fun tell(text: String) {
        notice.text = text
        notice.visibility = View.VISIBLE
    }

    private fun end(cookies: SiteCookies?) {
        if (ended) return
        ended = true
        val request = request ?: return
        web?.run { stopLoading(); destroy() }
        web = null
        if (pages.cleared == request.id) pages.clear { pages.answer(request.id, cookies) }
        // No page was opened for it, so there is nothing to remove.
        else pages.answer(request.id, cookies)
        finish()
    }

    /** Also what Back and Cancel lead to, which is no sign-in. */
    override fun finish() {
        if (request != null && !ended) end(null) else super.finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) end(null)
        web?.destroy()
        web = null
        if (pages.page === this) pages.page = null
    }

    internal companion object {
        const val REQUEST = "request"
        private const val CAUTION = "Allowing sites limits what the extension asks for, not what this page does. The site can send what you enter here on to another site before Renkan can stop it."
    }
}
