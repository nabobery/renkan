package app.renkan.backup

import app.renkan.library.LibraryCategory
import app.renkan.library.storage.FreshRestore

internal class RestoreBinding private constructor(
    private val contents: BackupContents,
    val shown: BackupState.Shown,
    private val revision: Long,
) {
    fun accepts(file: BackupContents, displayed: BackupState.Shown, result: Int, current: Long): Boolean =
        file === contents && displayed === shown && shown.result == result && current == revision

    suspend fun prepare(
        file: BackupContents,
        displayed: BackupState.Shown,
        result: Int,
        current: Long,
        map: suspend (BackupContents, BackupPreview, BackupLimits) -> FreshRestore,
    ): FreshRestore {
        if (!accepts(file, displayed, result, current)) throw PreviewRefusal(PreviewProblem.Unavailable)
        return map(contents, shown.preview, contents.limits)
    }

    companion object {
        suspend fun issue(file: BackupContents, result: Int, selection: PreviewSelection, revision: Long, categories: List<LibraryCategory>?) =
            RestoreBinding(file, BackupState.Shown(result, previewOf(file, selection, categories).frozen()), revision)
    }
}

private fun <T> List<T>.frozen(): List<T> = buildList { addAll(this@frozen) }
private fun <K, V> Map<K, V>.frozen(): Map<K, V> = buildMap { putAll(this@frozen) }
private fun RecordCount.frozen() = copy(omitted = omitted.frozen())
private fun CategoryConflicts.frozen() = copy(names = names.frozen())

private fun BackupPreview.frozen() = copy(
    groups = buildList { for (item in groups) add(item.copy(count = item.count.frozen())) },
    nonmembers = nonmembers.frozen(),
    chapters = chapters.frozen(),
    assignments = assignments.frozen(),
    titleFields = titleFields.frozen(),
    chapterFields = chapterFields.frozen(),
    blocked = blocked.frozen(),
    clashesInFile = clashesInFile.frozen(),
    conflicts = conflicts?.frozen(),
    losses = losses.frozen(),
    unusedFields = unusedFields.frozen(),
    titles = titles.copy(rows = titles.rows.frozen()),
)
