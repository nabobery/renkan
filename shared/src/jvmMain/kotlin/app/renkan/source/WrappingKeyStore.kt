package app.renkan.source

import java.io.IOException

/**
 * Protects the one key that encrypts this install's source secrets, in the operating system's key store, and gives it
 * back. Calls block and may show a system prompt, so callers make them off the UI thread.
 */
interface WrappingKeyStore {
    /**
     * The kept key. [WrappingKeyLookup.Missing] means the store is sure it holds none, never made or lost, and the
     * caller may then replace it, which leaves every secret it encrypted unreadable. A store that cannot tell, because
     * it is locked, refused or cannot be reached, answers [WrappingKeyLookup.Unavailable].
     */
    fun load(): WrappingKeyLookup

    /**
     * Keeps [key], [WrappingKeyLookup.KEY_BYTES] bytes, in place of any key before.
     *
     * @throws SourceSecretsUnavailableException when the store is locked, refuses it or cannot be reached.
     */
    @Throws(SourceSecretsUnavailableException::class)
    fun save(key: ByteArray)
}

/** What a [WrappingKeyStore] holds now. */
sealed interface WrappingKeyLookup {
    /** The key, of [KEY_BYTES] bytes. A store that holds a key of another length answers [Missing]. */
    class Present(key: ByteArray) : WrappingKeyLookup {
        init {
            require(key.size == KEY_BYTES) { "A wrapping key has $KEY_BYTES bytes." }
        }

        internal val key: ByteArray = key.copyOf()

        override fun toString() = "Present"
    }

    /** The store holds no key: one was never made, or it is lost. */
    data object Missing : WrappingKeyLookup

    /** The store could not say, because of [problem]. Nothing it encrypted may be replaced. */
    data class Unavailable(val problem: KeyStoreProblem) : WrappingKeyLookup

    companion object {
        const val KEY_BYTES = 32
    }
}

/** Why the key store could not answer now. Each may pass, so none of them means there is no secret. */
enum class KeyStoreProblem(internal val reason: String) {
    /** The store is locked, as before the person signs in to it. */
    Locked("is locked"),

    /** The person or the system refused Renkan access. */
    Denied("refused access"),

    /** The store is not running or failed. */
    Unavailable("cannot be reached"),
}

/**
 * The key store could not give the key now, so a secret may still be kept and a later call may read it. Its message
 * names only the [problem], never a secret, a path or anything the store printed.
 */
class SourceSecretsUnavailableException(val problem: KeyStoreProblem) : IOException("This device's key store ${problem.reason}.")
