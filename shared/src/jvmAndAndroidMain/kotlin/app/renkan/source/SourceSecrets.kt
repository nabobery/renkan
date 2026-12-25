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
