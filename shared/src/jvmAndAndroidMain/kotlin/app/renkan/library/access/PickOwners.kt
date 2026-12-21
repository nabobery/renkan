package app.renkan.library.access

/**
 * Routes picks to the windows that show system pickers, such as an app's activities in two tasks.
 * [K] names a launcher, and [R] is what its picker returns.
 *
 * Each [Owner] stands for one window across its recreation and has its own [PickResults], so a
 * window's results reach only its own picks. A pick launches from the owner last brought to the
 * front and waits for that owner's result, even when another owner comes to the front meanwhile.
 *
 * Use it from one thread, such as Android's main thread.
 */
class PickOwners<K, R : Any> {

    private var front: Owner? = null

    fun open(): Owner = Owner()

    /** Launches [key] from the owner in front and waits for its result. Null when no owner can launch it. */
    suspend fun pick(key: K): R? = front?.pick(key)

    inner class Owner internal constructor() {
        private val results = PickResults<K, R>()
        private var launcher: ((K) -> Boolean)? = null

        /** Launches through [launcher] from now on. Each instance of the window attaches its own. */
        fun attach(launcher: (K) -> Boolean) {
            this.launcher = launcher
        }

        /** Stops launching through [launcher], unless a later instance attached another meanwhile. */
        fun detach(launcher: (K) -> Boolean) {
            if (this.launcher === launcher) this.launcher = null
        }

        /** Makes this owner launch the next picks. */
        fun focus() {
            front = this
        }

        /**
         * Launches from this owner, even behind another one. Checks [claim] only when an earlier
         * result has cleared and a launcher is attached. Returns null if the launch is refused.
         */
        suspend fun pick(key: K, claim: () -> Boolean = { true }): R? = results.pick(key) {
            launcher?.let { launch -> claim() && launch(key) } ?: false
        }

        /** Delivers a result of launcher [key] to this owner's outstanding launch. */
        fun deliver(key: K, result: R?) = results.deliver(key, result)

        /** Ends this owner's picks for good, when its window is gone and its results can no longer arrive. */
        fun retire() {
            results.close()
            launcher = null
            if (front === this) front = null
        }
    }
}
