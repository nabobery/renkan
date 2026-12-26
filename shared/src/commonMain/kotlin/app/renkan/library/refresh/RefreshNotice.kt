package app.renkan.library.refresh

import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RefreshOutcome
import app.renkan.library.storage.RefreshResult

/** What the notice of a finished refresh says, in fixed words and counts of titles and chapters. It never names a title or a source. */
data class RefreshNotice(val title: String, val text: String)

/**
 * Gives the words of the notice of a finished run from its [results], or null when there is nothing worth telling: no
 * new chapters and no title that needs the person or could not be refreshed. Titles in [hidden] are neither named nor
 * counted, so a run whose only news is in hidden titles has no notice.
 *
 * The text tells new chapters first, then titles that require sign-in, titles that require website approval, and
 * titles that could not be refreshed. With no new chapters it says none were found only when a title that is not
 * hidden was refreshed, since otherwise Renkan could not find out. Titles skipped or from a source the person turned off are
 * not told, and neither are titles refreshed with no new chapters.
 */
fun refreshNotice(results: List<RefreshResult>, hidden: Set<EditionId>): RefreshNotice? {
    val shown = results.filter { it.editionId !in hidden }
    val withNew = shown.filter { it.newChapters > 0 }
    val chapters = withNew.sumOf { it.newChapters }
    val signIn = shown.count { it.outcome == RefreshOutcome.SignInNeeded }
    val site = shown.count { it.outcome == RefreshOutcome.SiteNotApproved }
    val failed = shown.count { it.outcome in notRefreshed }
    val problems = listOfNotNull(
        signIn.takeIf { it > 0 }?.let { counted(it, "title requires sign-in", "titles require sign-in") },
        site.takeIf { it > 0 }?.let { counted(it, "title requires website approval", "titles require website approval") },
        failed.takeIf { it > 0 }?.let { counted(it, "title could not be refreshed", "titles could not be refreshed") },
    )
    if (chapters == 0 && problems.isEmpty()) return null
    val news = when {
        chapters > 0 -> "${counted(chapters, "new chapter", "new chapters")} in ${counted(withNew.size, "title", "titles")}"
        shown.any { it.outcome == RefreshOutcome.Refreshed } -> "No new chapters found"
        else -> null
    }
    val title = if (chapters > 0) "Library refreshed" else "Library not fully refreshed"
    return RefreshNotice(title, (listOfNotNull(news) + problems).joinToString(", "))
}

private val notRefreshed = setOf(
    RefreshOutcome.SourceUnavailable,
    RefreshOutcome.RuntimeUnsupported,
    RefreshOutcome.SourceFailed,
    RefreshOutcome.ListingRefused,
)

private fun counted(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"
