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

/** The [KeyStoreProblem] behind this failure, when a key store that could not answer caused it, or null. */
fun Throwable.keyStoreProblem(): KeyStoreProblem? =
    generateSequence(this) { it.cause }.take(MAX_CAUSES).filterIsInstance<SourceSecretsUnavailableException>().firstOrNull()?.problem

private const val MAX_CAUSES = 8
