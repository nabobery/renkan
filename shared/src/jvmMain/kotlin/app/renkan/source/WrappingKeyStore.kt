package app.renkan.source

/**
 * Protects the one key that encrypts this install's source secrets, in the operating system's key store, and gives it
 * back. Calls block, so callers make them off the UI thread. They never show a system prompt: where the store would have
 * to ask the person, it answers [WrappingKeyLookup.Unavailable] or throws [SourceSecretsUnavailableException].
 */
interface WrappingKeyStore {
    /**
     * The kept key. [WrappingKeyLookup.Missing] means the store is sure it holds none, never made or lost, and the
     * caller may then replace it, which leaves every secret it encrypted unreadable. A store that cannot tell, because
     * it is locked, refused or cannot be reached, answers [WrappingKeyLookup.Unavailable].
     */
    fun load(): WrappingKeyLookup

    /**
     * Keeps [key], [WrappingKeyLookup.KEY_BYTES] bytes, in place of any key before that the store answered
     * [WrappingKeyLookup.Missing] for, and gives back the key it keeps now, which the caller encrypts with. A store that
     * finds a valid key another writer kept meanwhile keeps that one and gives it back in place of [key].
     *
     * @throws SourceSecretsUnavailableException when the store is locked, refuses it, cannot be reached, or holds an
     *   item it can't use as a key.
     */
    @Throws(SourceSecretsUnavailableException::class)
    fun save(key: ByteArray): WrappingKeyLookup.Present
}

/** What a [WrappingKeyStore] holds now. */
sealed interface WrappingKeyLookup {
    /**
     * The key, of [KEY_BYTES] bytes. A store that holds a key of another length answers [Missing] when its next save
     * replaces it, and [Unavailable] when it never does.
     */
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
