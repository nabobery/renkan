package app.renkan.library.storage

/** How the chapter's pages are tied to the imported chapter the claim is about. */
enum class ClaimedMatch {
    /** A source chapter with exactly the imported key. */
    Source,

    /** A file chosen for this chapter. */
    ChosenFile,

    /** Nothing ties the chapter's pages to the imported chapter. */
    None,
}

/**
 * What the reader looks at before it may offer to go near the page where the other app stopped.
 * [storedPage] is the page the other app stored, counted from 0 and kept exactly as stored, and
 * [claimedRead] is what the backup said about the chapter being read. [claimActive] says the claim
 * belongs to the chapter's current reading generation, and [match] says which chapter the claim is
 * about. For a source, [linkedTranslation] is its groups joined by ", "; for a file it is always
 * null, because files state no translation. [revisions] lists the manifest revisions of the chapter
 * in order, [pageCount] counts the pages of the current revision, and [readHere] says whether
 * anything was ever read or saved for the chapter here, in any generation.
 */
data class ClaimedPlaceFacts(
    val format: ImportFormat?,
    val storedPage: Long?,
    val claimedRead: Boolean?,
    val claimActive: Boolean,
    val match: ClaimedMatch,
    val importedTranslation: String?,
    val linkedTranslation: String?,
    val revisions: List<Int>,
    val pageCount: Int,
    val readHere: Boolean,
)

/**
 * The page, counted from 0, that the reader may offer to go near, or null when it offers nothing.
 * It offers a page only for an Android collection, when the stored page is at least 1 and at most
 * [ClaimedPlaceFacts.pageCount] minus 2 and stays in range as a Long before becoming an Int, when
 * the claim is active in the current generation and the backup didn't mark the chapter read, when
 * the chapter has a matching source or chosen file whose translation agrees, when the chapter still
 * has its first revision alone, and when nothing here was ever read or saved for it. Translations
 * agree when they are equal exactly after a blank or empty one counts as none.
 */
fun ClaimedPlaceFacts.page(): Int? {
    if (format != ImportFormat.Android) return null
    val stored = storedPage ?: return null
    if (stored < 1L || stored > pageCount - 2L) return null
    if (!claimActive || claimedRead == true) return null
    if (match == ClaimedMatch.None) return null
    if (translationOrNull(importedTranslation) != translationOrNull(linkedTranslation)) return null
    if (revisions != listOf(1)) return null
    if (readHere) return null
    return stored.toInt()
}

private fun translationOrNull(value: String?): String? = value?.takeUnless { it.isBlank() }

/** The page, counted from 0, in revision [revisionId] of a chapter read in [generation]. */
data class ClaimedPlace(val revisionId: ManifestRevisionId, val generation: Long, val page: Int)
