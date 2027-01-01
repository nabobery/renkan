package app.renkan.backup

/**
 * Keeps the recovery secret of each encrypted schedule in this device's secret store, so that it is never written to a
 * plain file, a log or a copy. [name] identifies the schedule and is never secret.
 */
internal interface SecretStore {
    /** Whether this device has a secret store Renkan can use. Checking writes nothing. */
    val available: Boolean

    /** Saves [secret] under [name], replacing what was there. */
    fun save(name: String, secret: RecoverySecret)

    /** The secret saved under [name], or null when nothing is. */
    fun load(name: String): RecoverySecret?

    /** Removes what is saved under [name]. Removing nothing succeeds. */
    fun delete(name: String)
}

/** The store failed. It never carries the secret, a path or what a store tool printed. */
internal class SecretStoreFailed : Exception()

/** The store answered and holds no secret under the name a schedule's records give, so it is gone for good on this device. */
internal class SecretLost : Exception()

/** A name can't start with a hyphen, which a store tool would read as an option. */
internal val storedName = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,63}")

internal fun requireStoredName(name: String) = require(storedName.matches(name))

/** The secret saved under [name], or null when it is missing or the store can't be read. */
internal fun SecretStore.loadOrNull(name: String): RecoverySecret? = try {
    load(name)
} catch (_: SecretStoreFailed) {
    null
}
