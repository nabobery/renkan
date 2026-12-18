package app.renkan.backup

enum class AmbiguityKind {
    SameKey,

    /**
     * Different text that Aidoku treats as equal. The records stay apart here, but Aidoku would join them,
     * so don't export them to it as they are.
     */
    SameCanonicalKey,
}

/** Rows of [group] that share an identity. [positions] lists all of them, and nothing here chooses one. */
data class AidokuAmbiguity(val group: BackupGroup, val kind: AmbiguityKind, val positions: List<Int>)

/**
 * What an [AidokuSnapshot] leaves out, can't resolve or must not show. Positions refer only to the
 * snapshot decoded with this report. It holds no key, name or value from the backup.
 */
class AidokuReport internal constructor(
    /** Ordered by group, field and reason. */
    val losses: List<BackupLoss>,
    val ambiguities: List<AidokuAmbiguity>,
    /** Why the last opened and last read dates of every library row are withheld. Empty when they may be shown. */
    val readingDates: Set<BlockReason>,
    private val reasons: (BackupGroup, Int) -> Set<BlockReason>,
    private val unresolvedRows: Map<BackupGroup, Set<Int>>,
) {
    /**
     * Every reason not to show or apply the row at [position] of [group], its title's included. An empty
     * set is an eligible row. A row behind both locks has a reason for each, so answering for one lock
     * must leave the other's. [group] is Manga, Library, Chapters, History, Trackers or Categories. Any
     * other group, or a position without a row, throws [IllegalArgumentException].
     */
    fun excluded(group: BackupGroup, position: Int): Set<BlockReason> = reasons(group, position)

    /**
     * Rows of [group] whose title details, or whose chapter, the backup does not hold. They can be shown
     * when they are eligible, but there is nothing to apply them to.
     */
    fun unresolved(group: BackupGroup): Set<Int> = unresolvedRows[group].orEmpty()
}
