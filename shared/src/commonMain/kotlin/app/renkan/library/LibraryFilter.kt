package app.renkan.library

import app.renkan.library.storage.CategoryId

/** Which editions of the library are listed. */
sealed interface LibraryFilter {
    data object All : LibraryFilter

    data object Favorites : LibraryFilter

    data class Category(val id: CategoryId, val chosenHidden: Boolean = false) : LibraryFilter
}

/** Whether [edition] belongs to at least one hidden category. */
fun LibraryState.isHidden(edition: LibraryEdition): Boolean {
    val hidden = categories.filter { it.hidden }.mapTo(HashSet()) { it.id }
    return edition.categories.any { it in hidden }
}

/**
 * The editions [filter] lists. An edition in a hidden category is left out of [LibraryFilter.All]
 * and [LibraryFilter.Favorites], even when it also belongs to a category that is not hidden, and is
 * shown in a chosen open category only if it has no imported origin. A category that no longer exists lists nothing.
 */
fun LibraryState.editionsFor(filter: LibraryFilter): List<LibraryEdition> = when (filter) {
    LibraryFilter.All -> editions.filterNot { isHidden(it) }
    LibraryFilter.Favorites -> editions.filter { it.favorite && !isHidden(it) }
    is LibraryFilter.Category -> {
        val hiddenChosen = categories.any { it.id == filter.id && it.hidden }
        editions.filter { filter.id in it.categories && (it.importedFrom == null || hiddenChosen || !isHidden(it)) }
    }
}

/**
 * The first [LibraryState.HISTORY_LENGTH] chapters of [LibraryState.history], leaving out chapters of
 * editions in hidden categories first, unless [includeHidden].
 */
fun LibraryState.historyFor(includeHidden: Boolean): List<LibraryHistoryEntry> {
    if (includeHidden) return history.take(LibraryState.HISTORY_LENGTH)
    val hidden = editions.filter { isHidden(it) }.mapTo(HashSet()) { it.id }
    return history.filterNot { it.hidden || it.editionId in hidden }.take(LibraryState.HISTORY_LENGTH)
}
