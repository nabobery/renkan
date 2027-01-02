package app.renkan.backup

/**
 * Whether this scan opened a scheduled or manual copy, the kinds recovery offers, that was encrypted and unopened in
 * [before]. A file that went away opens nothing.
 */
internal fun CopyScan.opened(before: CopyScan): Boolean {
    val locked = before.problems.filterValues { it == CopyProblem.Locked }.keys
    return (scheduled.values.flatten() + manual).any { it.path in locked }
}
