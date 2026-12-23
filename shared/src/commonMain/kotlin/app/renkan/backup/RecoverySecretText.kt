package app.renkan.backup

/**
 * The recovery secret of a new encrypted schedule, shown once so that the person can save it. [toString] leaves the
 * secret out, so that printing the screen's state never reveals it.
 */
class RecoverySecretText(val text: String) {
    override fun toString() = "RecoverySecretText(hidden)"
}
