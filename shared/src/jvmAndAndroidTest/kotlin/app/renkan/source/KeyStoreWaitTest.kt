package app.renkan.source

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class KeyStoreWaitTest {
    @Test
    fun callersThatArriveTogetherShareOneCheckEvenWhenItEndsAtOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val time = TestTimeSource()
        try {
            repeat(ROUNDS) { round ->
                val checks = AtomicInteger()
                val wait = KeyStoreWait(scope, { checks.incrementAndGet(); KeyStoreCheck.Ready }, { listOf(1.hours) }, { time }) {}
                val go = CompletableDeferred<Unit>()
                val callers = List(CALLERS) {
                    scope.async {
                        go.await()
                        wait.checkAgain()
                    }
                }
                go.complete(Unit)
                // The clock stands still, so every caller joins the one check or gets its answer.
                assertEquals(List(CALLERS) { KeyStoreCheck.Ready }, withTimeout(10_000) { callers.awaitAll() }, "round $round")
                assertEquals(1, checks.get(), "round $round")
            }
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val ROUNDS = 500
        const val CALLERS = 16
    }
}
