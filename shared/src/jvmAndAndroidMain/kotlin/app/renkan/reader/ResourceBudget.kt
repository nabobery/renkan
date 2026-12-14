package app.renkan.reader

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * An amount of a resource, such as bytes of memory or open decoders, that every reading session in
 * the process shares. Work reserves what it needs before it allocates or opens anything, and holds
 * the [Reservation] until the resource is actually freed, so a session that is still closing keeps
 * what it has not released yet.
 *
 * Requests are served in order. A request that waits keeps later ones from overtaking it, so a large
 * reservation is not starved by small ones.
 */
class ResourceBudget(val capacity: Long) {

    init {
        require(capacity > 0) { "A budget needs a positive capacity." }
    }

    private class Waiter(val amount: Long, val granted: CompletableDeferred<Reservation>) {
        /** Set with the lock held when the request is granted. */
        var reservation: Reservation? = null
    }

    private val lock = Any()
    private var used = 0L
    private var highest = 0L
    private val waiters = ArrayDeque<Waiter>()

    /** The amount reserved now. */
    val inUse: Long get() = synchronized(lock) { used }

    /** The most that was reserved at once. */
    val peak: Long get() = synchronized(lock) { highest }

    /** Whether a request is waiting for reservations to be released. */
    val isContended: Boolean get() = synchronized(lock) { waiters.isNotEmpty() }

    /** Reserves [amount] when it fits now and no earlier request waits, and otherwise returns null. */
    fun tryReserve(amount: Long): Reservation? {
        require(amount >= 0) { "A reservation cannot be negative." }
        synchronized(lock) {
            return if (waiters.isEmpty() && used + amount <= capacity) grant(amount) else null
        }
    }

    /**
     * Reserves [amount], waiting for earlier reservations to be released when it does not fit yet.
     *
     * @throws BudgetExceededException at once when [amount] exceeds [capacity], since it can never fit.
     */
    suspend fun reserve(amount: Long): Reservation {
        require(amount >= 0) { "A reservation cannot be negative." }
        if (amount > capacity) throw BudgetExceededException(amount, capacity)
        val waiter = synchronized(lock) {
            if (waiters.isEmpty() && used + amount <= capacity) return grant(amount)
            Waiter(amount, CompletableDeferred()).also(waiters::addLast)
        }
        try {
            return waiter.granted.await()
        } catch (failure: CancellationException) {
            val granted = synchronized(lock) {
                waiters.remove(waiter)
                serveWaiters()
                waiter.reservation
            }
            granted?.release()
            throw failure
        }
    }

    private fun release(amount: Long) {
        synchronized(lock) {
            used -= amount
            check(used >= 0) { "More was released than reserved." }
            serveWaiters()
        }
    }

    private fun keepPart(amount: Long, kept: Long): Reservation {
        synchronized(lock) {
            used -= amount - kept
            serveWaiters()
            return Reservation(this, kept)
        }
    }

    /** Grants waiting requests in order while the first one fits. Called with [lock] held. */
    private fun serveWaiters() {
        while (true) {
            val next = waiters.firstOrNull() ?: return
            if (used + next.amount > capacity) return
            waiters.removeFirst()
            val reservation = grant(next.amount)
            next.reservation = reservation
            next.granted.complete(reservation)
        }
    }

    private fun grant(amount: Long): Reservation {
        used += amount
        highest = maxOf(highest, used)
        return Reservation(this, amount)
    }

    /** A part of a [ResourceBudget]. Releasing it returns it once, however often [release] is called. */
    class Reservation internal constructor(private val budget: ResourceBudget, val amount: Long) {
        private val released = AtomicBoolean()

        /** Returns the amount to the budget. True for the call that released it, false for later ones. */
        fun release(): Boolean {
            if (!released.compareAndSet(false, true)) return false
            budget.release(amount)
            return true
        }

        /**
         * Returns all but [kept] of the amount to the budget, and the rest as a new reservation. This
         * one counts as released, so releasing it again does nothing.
         */
        fun keep(kept: Long): Reservation {
            require(kept in 0..amount) { "Only part of a reservation can be kept." }
            check(released.compareAndSet(false, true)) { "The reservation was released." }
            return budget.keepPart(amount, kept)
        }

        val isReleased: Boolean get() = released.get()
    }
}

/** A request larger than the whole budget, which no amount of waiting can satisfy. */
class BudgetExceededException(val amount: Long, val capacity: Long) :
    Exception("$amount exceeds the budget of $capacity.")
