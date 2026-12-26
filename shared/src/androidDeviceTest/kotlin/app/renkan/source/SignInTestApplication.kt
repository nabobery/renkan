package app.renkan.source

import android.app.Application
import app.renkan.library.downloads.HasDownloadJobs
import app.renkan.library.offline.fixtureJobs

class SignInTestApplication : Application(), HasSignInPages, HasDownloadJobs {
    override val downloadJobs by lazy { fixtureJobs(this) }

    /** What deletes, which a test may replace. */
    internal var websiteData: WebsiteData = InstalledWebsiteData
    override val signInPages by lazy { SignInPages(this) { then -> websiteData.delete(then) } }
}
