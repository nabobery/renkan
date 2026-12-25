package app.renkan.library.downloads

import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadPause
import app.renkan.library.storage.DownloadStatus
import app.renkan.library.storage.DownloadWait

/** What a running request says instead of its queued state. */
const val DOWNLOADING_WORDS = "Downloading"

/** The fixed words for one request's [DownloadStatus]. They never name a title, a chapter or a source. */
fun DownloadStatus.words(): String = when (this) {
    is DownloadStatus.Queued -> if (nextAttemptAt == null) "Queued" else "Queued to try again"
    is DownloadStatus.Waiting -> reason.words()
    is DownloadStatus.Paused -> reason.words()
    is DownloadStatus.Failed -> reason.words()
}

fun DownloadWait.words(): String = when (this) {
    DownloadWait.SignInNeeded -> "Requires sign-in"
    DownloadWait.SiteNotApproved -> "Requires website approval"
    DownloadWait.SourceUnavailable -> "Waits for its source"
    DownloadWait.SourceTurnedOff -> "Needs its source turned on"
    DownloadWait.RuntimeUnsupported -> "Needs a runtime Renkan does not have"
    DownloadWait.AccountChanged -> "Needs you to confirm the new account"
}

fun DownloadPause.words(): String = when (this) {
    DownloadPause.ByPerson -> "Paused"
    DownloadPause.EditionRemoved -> "Paused because its title was removed from the library"
}

fun DownloadFailure.words(): String = when (this) {
    DownloadFailure.RetriesExhausted -> "Failed after every attempt allowed"
    DownloadFailure.PagesChanged -> "Failed because the source lists other pages now"
}
