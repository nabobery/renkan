package app.renkan.source

import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewFeature

/** What web pages kept on the device, which every web view of the app shares. */
internal fun interface WebsiteData {
    /** Deletes all of it and tells [then] on the main thread once that is over. Call on the main thread. */
    fun delete(then: (Deletion) -> Unit)
}

internal enum class Deletion {
    Complete,
    Incomplete,

    /** The web view of the device can't delete all of it, so nothing was. */
    Unsupported,
}

internal object InstalledWebsiteData : WebsiteData {
    override fun delete(then: (Deletion) -> Unit) {
        val notStarted = try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) {
                WebStorageCompat.deleteBrowsingData(WebStorage.getInstance()) {
                    val cookies = CookieManager.getInstance()
                    cookies.flush()
                    then(if (cookies.hasCookies()) Deletion.Incomplete else Deletion.Complete)
                }
                null
            } else {
                Deletion.Unsupported
            }
        } catch (_: RuntimeException) {
            // What a device throws that has no web view, or whose web view is just being replaced.
            Deletion.Incomplete
        }
        notStarted?.let(then)
    }
}
