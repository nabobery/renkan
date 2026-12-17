package app.renkan.backup

import app.renkan.library.storage.MergeLimits

internal enum class MergePhase {
    /** Before the library is read. */
    Compare,

    /** Before a plan is made for changed choices, with the facts in memory. */
    Plan,
}

internal data class MergeUsage(val phase: MergePhase, val file: RestoreUsage, val limits: MergeLimits)

/**
 * Names the bytes that the facts and one plan of a comparison may take beside the decoded file, or null to decline.
 * It is apart from [RestoreCapacity], since what is measured for a first import says nothing about a merge.
 */
internal fun interface MergeCapacity {
    suspend fun admit(target: RestoreTarget, usage: MergeUsage): Long?
}

/** Without one, a library that has content takes no import. */
internal class MergePolicy(val limits: MergeLimits, val capacity: MergeCapacity) {
    /** What has to fit at least, whatever [capacity] answers: the facts and the one title that is read at a time. */
    val leastBytes: Long? = limits.maxKeptBytes.takeIf { it <= Long.MAX_VALUE - limits.maxTitleBytes }?.plus(limits.maxTitleBytes)
}
