package app.renkan.source

import app.renkan.library.storage.SourceInstanceId
import java.io.IOException

/** Keeps how the person signs in to each source, on this device only and apart from the library. */
interface SourceSecrets {
    /** The secret of [id], or null when there is none that can be read any more. */
    @Throws(IOException::class)
    suspend fun read(id: SourceInstanceId): String?

    @Throws(IOException::class)
    suspend fun write(id: SourceInstanceId, secret: String)

    /** Does nothing when there is none. */
    @Throws(IOException::class)
    suspend fun delete(id: SourceInstanceId)

    /**
     * Whether the key store can give the key now. Asks the store even where no source has a secret, and never reads,
     * writes or deletes a secret, or makes, replaces or removes a key.
     */
    suspend fun checkKeyStore(): KeyStoreCheck
}

/** What [SourceSecrets.checkKeyStore] found. */
sealed interface KeyStoreCheck {
    /** The key store gave the key. */
    data object Ready : KeyStoreCheck

    /** The key store holds no key, so no secret can be read, and the next one written makes a key. */
    data object NoKey : KeyStoreCheck

    /** The key store could not answer now, because of [problem]. */
    data class Waiting(val problem: KeyStoreProblem) : KeyStoreCheck
}

/**
 * The key store could not give the key now, so a secret may still be kept and a later call may read it. Its message
 * names only the [problem], never a secret, a path or anything the store printed.
 */
class SourceSecretsUnavailableException(val problem: KeyStoreProblem) : IOException("This device's key store ${problem.reason}.")

/** The [KeyStoreProblem] behind this failure, when a key store that could not answer caused it, or null. */
fun Throwable.keyStoreProblem(): KeyStoreProblem? = generateSequence(this) { it.cause }.take(MAX_CAUSES).firstNotNullOfOrNull { failure ->
    (failure as? SourceSecretsUnavailableException)?.problem ?: (failure as? HasSourceProblem)?.problem?.keyStoreProblem
}

private const val MAX_CAUSES = 8
