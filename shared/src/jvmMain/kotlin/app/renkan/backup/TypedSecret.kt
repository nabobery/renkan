package app.renkan.backup

/** The recovery secret the person typed or pasted, or null when it isn't one. Spaces around it are ignored. */
internal fun typedSecret(text: String): RecoverySecret? = try {
    RecoverySecret.parse(text.trim())
} catch (_: IllegalArgumentException) {
    null
}

/** How many files in the folder are encrypted and weren't opened. */
internal fun CopyScan.locked() = problems.values.count { it == CopyProblem.Locked }
