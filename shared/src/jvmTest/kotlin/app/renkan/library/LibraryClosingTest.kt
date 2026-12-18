package app.renkan.library

import app.renkan.backup.CountingDispatcher
import app.renkan.backup.RestoreFixture
import app.renkan.backup.chapter
import app.renkan.backup.endingAfter
import app.renkan.backup.privateField
import app.renkan.backup.series
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.seed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What asking the library for an action does once closing began, and what closing waits for. */
class LibraryClosingTest {

    /** Closing stops at the connection, after it stopped actions and before it closes the database. */
    @Test
    fun closingStopsAnActionAskedForAfterItBegan() = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val fixture = RestoreFixture(path)
        val asked = AtomicInteger()
        fixture.pickArchive = { asked.incrementAndGet(); null }
        val atConnection = CompletableDeferred<Unit>()
        val closes = AtomicInteger()
        val finish = CountDownLatch(1)
        fixture.driver.beforeClose = {
            closes.incrementAndGet()
            atConnection.complete(Unit)
            check(finish.await(20, SECONDS))
        }
        endingAfter(
            {
                withTimeout(30_000) {
                    fixture.ready()
                    val closing = fixture.library.closeInBackground()
                    atConnection.await()
                    fixture.library.addFile()
                    assertNull(fixture.library.state.value.activity)
                    // Nothing of the action runs, so no activity shows and the picker is never asked.
                    assertNull(withTimeoutOrNull(300) { fixture.library.state.first { it.activity != null } })
                    assertEquals(0, asked.get())
                    finish.countDown()
                    closing.join()
                    assertEquals(1, closes.get())
                    assertTrue(fixture.library.state.value.loaded)
                }
            },
            { finish.countDown() },
            { fixture.end() },
        )
    }

    /**
     * Closing waits for an action it admitted, so the database closes only after the action ended. The
     * picker blocks the action until the test lets it go.
     */
    @Test
    fun closingWaitsForAnActionAdmittedBeforeIt() = libraryTest { path ->
        seed(path) { series(7, "S") { chapter("c") } }
        val fixture = RestoreFixture(path, libraryDispatcher = CountingDispatcher())
        val tasks = checkNotNull(fixture.libraryDispatcher)
        val picked = CompletableDeferred<Unit>()
        fixture.pickArchive = { picked.await(); null }
        // The action the library ran when it closed its connection.
        val runningAtClose = CompletableDeferred<Job?>()
        val closed = CompletableDeferred<Unit>()
        fixture.driver.beforeClose = {
            runningAtClose.complete(fixture.library.privateField("running") as Job?)
            closed.complete(Unit)
        }
        // Holds the call that admits the action once the activity shows and before the action is registered.
        val admitting = CompletableDeferred<Unit>()
        val admitted = CountDownLatch(1)
        var adding: Thread? = null
        var closing: Thread? = null
        val closingJob = CompletableDeferred<Job>()
        endingAfter(
            {
                withTimeout(30_000) {
                    fixture.ready()
                    tasks.onDispatch = {
                        tasks.onDispatch = {}
                        admitting.complete(Unit)
                        check(admitted.await(20, SECONDS))
                    }
                    adding = Thread({ fixture.library.addFile() }, "adding").apply { isDaemon = true; start() }
                    admitting.await()
                    assertEquals(LibraryActivity.Adding, fixture.library.state.value.activity)
                    closing = Thread({ closingJob.complete(fixture.library.closeInBackground()) }, "closing").apply { isDaemon = true; start() }
                    // Closing either waits to be admitted while the action registers, or reached the connection without it.
                    while (closing?.state != Thread.State.BLOCKED && !closed.isCompleted) delay(5)
                    assertNull(withTimeoutOrNull(500) { closed.await() })
                    admitted.countDown()
                    closingJob.await().join()
                    assertTrue(closed.isCompleted)
                    assertTrue(runningAtClose.await()?.isCompleted == true)
                }
            },
            { admitted.countDown() },
            { picked.complete(Unit) },
            { adding?.join(5_000) },
            { closing?.join(5_000) },
            { fixture.end() },
        )
    }
}
