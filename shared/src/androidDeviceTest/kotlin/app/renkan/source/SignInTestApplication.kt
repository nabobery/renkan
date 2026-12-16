package app.renkan.source

import android.app.Application

class SignInTestApplication : Application(), HasSignInPages {
    /** What deletes, which a test may replace. */
    internal var websiteData: WebsiteData = InstalledWebsiteData
    override val signInPages by lazy { SignInPages(this) { then -> websiteData.delete(then) } }
}
