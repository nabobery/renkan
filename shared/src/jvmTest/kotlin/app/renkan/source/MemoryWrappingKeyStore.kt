package app.renkan.source

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** A key store in memory, so that no test reaches the login keychain or raises a system prompt. */
internal class MemoryWrappingKeyStore : WrappingKeyStore {
    /** What the store answers while it is set, as when it is locked. */
    @Volatile var problem: KeyStoreProblem? = null

    /** Run at the start of each load, on the thread that loads. */
    @Volatile var loading: () -> Unit = {}

    @Volatile private var kept: ByteArray? = null

    val loads = AtomicInteger()
    val saves = AtomicInteger()

    /** The threads that called the store. */
    val callers = ConcurrentLinkedQueue<Thread>()

    /** Forgets the key, as after the person removed it from their keychain. */
    fun lose() {
        kept = null
    }

    override fun load(): WrappingKeyLookup {
        callers += Thread.currentThread()
        loading()
        loads.incrementAndGet()
        problem?.let { return WrappingKeyLookup.Unavailable(it) }
        return kept?.let(WrappingKeyLookup::Present) ?: WrappingKeyLookup.Missing
    }

    override fun save(key: ByteArray): WrappingKeyLookup.Present {
        callers += Thread.currentThread()
        saves.incrementAndGet()
        problem?.let { throw SourceSecretsUnavailableException(it) }
        kept = key.copyOf()
        return WrappingKeyLookup.Present(key)
    }
}
