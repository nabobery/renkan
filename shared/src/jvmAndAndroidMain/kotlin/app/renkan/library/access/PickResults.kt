package app.renkan.library.access

import kotlinx.coroutines.CompletableDeferred

/**
 * Hands the results of system pickers to the picks that launched them. [K] names a launcher, and
 * [R] is what its picker returns.
 *
 * A launcher's results carry nothing that tells its launches apart, and pickers stacked by two
 * launches may return in either order. So each launcher has at most one launch outstanding, and
 * its next result belongs to that launch. A pick cancelled while its picker is open stays
 * outstanding until the picker returns, and that late result is dropped. A later pick of the same
 * launcher launches only then. A result with nothing outstanding, such as one restored after the
 * process ended, is dropped too. Once [close]d, nothing is launched again.
 */
class PickResults<K, R : Any> {

    private val outstanding = HashMap<K, CompletableDeferred<R?>>()
    private var closed = false

    /**
     * Waits until no launch of [key] is outstanding, then runs [launch] and waits for its result.
     * Returns null without launching once closed, and null when [launch] returns false.
     */
    suspend fun pick(key: K, launch: () -> Boolean): R? {
        val place = CompletableDeferred<R?>()
        while (true) {
            val earlier = synchronized(outstanding) {
                if (closed) return null
                outstanding.putIfAbsent(key, place)
            } ?: break
            earlier.join()
        }
        val launched = try {
            launch()
        } catch (failure: Throwable) {
            leave(key, place)
            throw failure
        }
        if (!launched) {
            leave(key, place)
            return null
        }
        return place.await()
    }

    /** Delivers a result of launcher [key] to its outstanding launch. */
    fun deliver(key: K, result: R?) {
        synchronized(outstanding) { outstanding.remove(key) }?.complete(result)
    }

    /**
     * Ends every outstanding launch and refuses later ones: waiting picks receive null, results that
     * arrive later are dropped and nothing is launched again. Call when the launchers are gone for good.
     */
    fun close() {
        val places = synchronized(outstanding) {
            closed = true
            outstanding.values.toList().also { outstanding.clear() }
        }
        places.forEach { it.complete(null) }
    }

    private fun leave(key: K, place: CompletableDeferred<R?>) {
        synchronized(outstanding) { outstanding.remove(key, place) }
        place.complete(null)
    }
}
