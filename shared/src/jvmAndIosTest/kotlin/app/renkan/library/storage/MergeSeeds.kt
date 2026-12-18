package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.backup.ANDROID_RESTORE_VERSION
import app.renkan.backup.BackupContents
import app.renkan.backup.BackupLimits
import app.renkan.backup.Fields
import app.renkan.backup.MergeChoices
import app.renkan.backup.MergeComparison
import app.renkan.backup.MergeFacts
import app.renkan.backup.MergePlan
import app.renkan.backup.MergeScope
import app.renkan.backup.PreviewGroup
import app.renkan.backup.PreviewSelection
import app.renkan.backup.ReviewedMerge
import app.renkan.backup.SupportedGroups
import app.renkan.backup.TestDecisionHash
import app.renkan.backup.amplyLimited
import app.renkan.backup.compareDestination
import app.renkan.backup.freshRestoreOf
import app.renkan.backup.importGroups
import app.renkan.backup.into
import app.renkan.backup.komikku
import app.renkan.backup.previewOf
import app.renkan.backup.someCollection
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

internal suspend fun seed(path: String, groups: Set<PreviewGroup> = SupportedGroups, fields: Fields) = seed(path, komikku(fields), groups)

internal suspend fun seed(path: String, contents: BackupContents, groups: Set<PreviewGroup> = SupportedGroups) {
    val shown = previewOf(contents, PreviewSelection(groups), emptyList())
    val attempt = ImportFixture.attempt(collection = someCollection, adapterVersion = ANDROID_RESTORE_VERSION, groups = shown.importGroups())
    val restore = freshRestoreOf(contents, shown, BackupLimits())
    withLibrary(path) { db -> db.write { it.imports.restoreFresh(attempt, restore, ImportFixture.at) } }
}

/** Compares and requires that every row stays as it was. */
internal suspend fun comparison(path: String, contents: BackupContents, scope: MergeScope = into(), limits: MergeLimits = amplyLimited): MergeComparison {
    assertEquals(emptyList(), integrityProblems(path))
    val before = libraryRows(path)
    val found = withLibrary(path) { compareDestination(contents, scope, it, limits) }
    assertEquals(before, libraryRows(path))
    return found
}

internal suspend fun compared(path: String, contents: BackupContents, scope: MergeScope = into()): MergeFacts =
    assertIs<MergeComparison.Ready>(comparison(path, contents, scope)).facts

/** Compares [contents] with the library at [path] and confirms [choices]. */
internal suspend fun reviewed(
    path: String,
    contents: BackupContents,
    choices: MergeChoices,
    scope: MergeScope = into(),
    id: String = "attempt-2",
    newCollection: String? = null,
    limits: MergeLimits = amplyLimited,
): ReviewedMerge = ReviewedMerge.of(
    MergePlan(compared(path, contents, scope), choices), Sha256("b".repeat(64)), "komikku", ImportAttemptId(id), newCollection?.let(::ImportCollectionId), limits, TestDecisionHash(),
)

internal val mergedAt = Instant.fromEpochMilliseconds(1_700_000_009_999)

/** Writes [merge] and requires its exact receipt and a sound file. */
internal suspend fun written(path: String, merge: ReviewedMerge, at: Instant = mergedAt): ImportReceipt {
    val receipt = withLibrary(path) { it.writeMerge(merge, at) }
    assertEquals(ImportReceipt(merge.attempt, at, merge.counts), receipt)
    assertEquals(receipt, withLibrary(path) { db -> db.read { it.imports.receipt(merge.attempt.id) } })
    assertEquals(emptyList(), integrityProblems(path))
    return receipt
}

/** Requires that comparing [contents] again finds nothing to write under any choice of groups in [choices]. */
internal suspend fun assertReplayed(path: String, contents: BackupContents, choices: MergeChoices, scope: MergeScope = into()) {
    val plan = MergePlan(compared(path, contents, scope), choices)
    assertEquals(0, plan.effects.size, "${plan.effects}")
}

/** How many rows of each table are gone and new, where a changed row is both. Leaves out the receipt. */
internal fun rowChanges(before: List<String>, after: List<String>): Map<String, String> {
    fun count(rows: List<String>) = rows.groupingBy { it }.eachCount()
    val (old, new) = count(before) to count(after)
    fun tables(one: Map<String, Int>, other: Map<String, Int>) =
        one.flatMap { (row, count) -> List(maxOf(0, count - (other[row] ?: 0))) { row.substringBefore('|') } }.groupingBy { it }.eachCount()
    val (gone, added) = tables(old, new) to tables(new, old)
    return (gone.keys + added.keys).filter { !it.startsWith("import_receipt") && it != "import_commit" }.sorted().associateWith { "-${gone[it] ?: 0} +${added[it] ?: 0}" }
}

internal fun query(path: String, sql: String): List<String> = withRawConnection(path) { it.rows(sql) }
