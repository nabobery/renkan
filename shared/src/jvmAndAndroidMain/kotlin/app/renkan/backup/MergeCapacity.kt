package app.renkan.backup

import app.renkan.library.storage.MergeLimits

internal enum class MergePhase {
    /** Before the library is read. */
    Compare,

    /** Before a plan is made for changed choices, with the facts in memory. */
    Plan,

    /** Before a plan is fixed for confirmation, beside the comparison that stays shown. */
    Prepare,

    /** Before that plan is written, once nothing has to be waited for. */
    Commit,
}

/** [effects] counts what the plan would write, and is 0 until it is known. */
internal data class MergeUsage(val phase: MergePhase, val file: RestoreUsage, val limits: MergeLimits, val effects: Int = 0) {
    /** The least a set of this comparison's facts may take: what the measured runs asked for, so that two sets fit. */
    fun leastBytes() = limits.maxKeptBytes + limits.maxTitleBytes
}

/**
 * Names the bytes that the facts and one plan of a comparison may take beside the decoded file, or null to decline.
 * [MergePhase.Prepare] and [MergePhase.Commit] name what a second set takes beside the first, with what writing it needs.
 * It is apart from [RestoreCapacity], since what is measured for a first import says nothing about a merge.
 */
/** Thrown by a [MergeCapacity] when the library's disk can't take the import, which leaves the comparison open. */
internal class MergeSpaceRefusal : Exception()

/** Thrown by a [MergeCapacity] when the file holds more than the library may merge, before anything is compared. */
internal class MergeSizeRefusal : Exception()

internal fun interface MergeCapacity {
    suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long?
}

/** Without one, a library that has content takes no import. */
internal class MergePolicy(val limits: MergeLimits, val capacity: MergeCapacity) {
    /** What has to fit at least, whatever [capacity] answers: the facts and the one title that is read at a time. */
    val leastBytes: Long? = limits.maxKeptBytes.takeIf { it <= Long.MAX_VALUE - limits.maxTitleBytes }?.plus(limits.maxTitleBytes)

    companion object {
        /** A policy for the comparisons that [shares] leaves room for, which hold two sets of their facts. */
        fun within(shares: BackupShares, capacity: MergeCapacity): MergePolicy {
            val limits = checkNotNull(shares.mergeLimits) { "A library that merges needs a share of its own." }
            return MergePolicy(limits, capacity)
        }
    }
}
