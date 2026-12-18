package app.renkan.backup

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class PendingOpensTest {

    /** What one opening returns. */
    private class Opened(val key: String)

    /** Openings that stall until [answer], as on a provider or disk that stopped answering. */
    private val answer = CountDownLatch(1)
    private val entered = Semaphore(0)
    private val calls = CopyOnWriteArrayList<String>()
    private val cancelled = AtomicInteger()
    private val closedLate = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() {
        answer.countDown()
    }

    private suspend fun PendingOpens.stalled(key: String): Opened = open(key, onCancel = { cancelled.incrementAndGet() }, closeLate = { closedLate += it.key }) {
        calls += key
        entered.release()
        answer.await()
        Opened(key)
    }

    private suspend fun enter() = withContext(Dispatchers.IO) { assertTrue(entered.tryAcquire(10, TimeUnit.SECONDS)) }

    @Test
    fun aKeyThatIsStillBeingOpenedIsWaitedForAndNotOpenedAgain() = runBlocking<Unit> {
        val pending = PendingOpens(limit = 2)
        repeat(3) { attempt ->
            val opening = launch(Dispatchers.Default) { pending.stalled("a") }
            if (attempt == 0) enter() else assertNull(withTimeoutOrNull(100) { opening.join() }, "the same key is still being opened")
            withTimeout(5_000) { opening.cancelAndJoin() }
        }
        assertEquals(listOf("a"), calls)
        assertEquals(1, cancelled.get(), "only the opening that ran is cancelled")
    }

    @Test
    fun fewStalledKeysRefuseTheNextUntilOneAnswers() = runBlocking<Unit> {
        val pending = PendingOpens(limit = 2)
        for (key in listOf("a", "b")) {
            val opening = launch(Dispatchers.Default) { pending.stalled(key) }
            enter()
            withTimeout(5_000) { opening.cancelAndJoin() }
        }
        assertFailsWith<IOException> { pending.open("c", closeLate = {}) { error("opened") } }
        assertEquals(listOf("a", "b"), calls)
        assertEquals(2, cancelled.get())

        answer.countDown()
        var opened: Opened? = null
        withTimeout(10_000) {
            while (opened == null) {
                opened = try {
                    pending.open("c", closeLate = { error("closed") }) { Opened("c") }
                } catch (_: IOException) {
                    delay(5)
                    null
                }
            }
        }
        assertEquals("c", opened?.key)
        withTimeout(10_000) { while (closedLate.size < 2) delay(5) }
        assertEquals(setOf("a", "b"), closedLate.toSet())
    }

    @Test
    fun aFailedOpeningFreesItsKey() = runBlocking<Unit> {
        val pending = PendingOpens(limit = 1)
        assertFailsWith<IOException> { pending.open<Opened>("a", closeLate = {}) { throw IOException("refused") } }
        assertFailsWith<IllegalStateException> { pending.open<Opened>("a", closeLate = {}) { error("broken") } }
        assertEquals("b", pending.open("b", closeLate = {}) { Opened("b") }.key)
    }
}
