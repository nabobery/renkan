package app.renkan.source

import android.app.Application
import app.renkan.library.downloads.HasDownloadJobs
import app.renkan.library.offline.fixtureJobs
import app.renkan.library.refresh.HasRefreshJobs
import app.renkan.library.refresh.RefreshJobs

class SignInTestApplication : Application(), HasSignInPages, HasDownloadJobs, HasRefreshJobs {
    override val downloadJobs by lazy { fixtureJobs(this) }

    /** What deletes, which a test may replace. */
    internal var websiteData: WebsiteData = InstalledWebsiteData
    override val signInPages by lazy { SignInPages(this) { then -> websiteData.delete(then) } }

    /** What the refresh job runs, which a test that starts it sets first. */
    @Volatile override var refreshJobs: RefreshJobs? = null
}
