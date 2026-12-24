package app.renkan.backup

/** The recovery secret the person typed or pasted, or null when it isn't one. Spaces around it are ignored. */
internal fun typedSecret(text: String): RecoverySecret? = try {
    RecoverySecret.parse(text.trim())
} catch (_: IllegalArgumentException) {
    null
}

/**
 * Whether this scan opened a scheduled or manual copy, the kinds recovery offers, that was encrypted and unopened in
 * [before]. A file that went away opens nothing.
 */
internal fun CopyScan.opened(before: CopyScan): Boolean {
    val locked = before.problems.filterValues { it == CopyProblem.Locked }.keys
    return (scheduled.values.flatten() + manual).any { it.path in locked }
}
