package app.renkan.library.storage

import app.renkan.catalog.PackageFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

class LibraryDatabaseCloseTest {

    @Test
    fun closeWaitsForTheRunningTransactionToCommit() = libraryTest { path ->
        val db = LibraryDatabase.open(path, PackageFormat.Apk)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        withTimeout(TIMEOUT_SECONDS.seconds) {
            coroutineScope {
                val write = async(Dispatchers.IO) {
                    db.write { writer ->
                        writer.importEdition(SyntheticSeed.standard).also {
                            entered.countDown()
                            check(release.await(TIMEOUT_SECONDS, SECONDS)) { "The test did not release the write." }
                        }
                    }
                }
                try {
                    assertTrue(entered.await(TIMEOUT_SECONDS, SECONDS), "The write did not start.")
                    // Queues close behind the write before the check below. Close resumes on IO, not
                    // on this busy thread, so the check sees a close that did not wait.
                    val closing = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { db.close() }
                    assertFalse(closing.isCompleted)
                    release.countDown()
                    write.await()
                    closing.await()
                } finally {
                    release.countDown()
                }
            }
        }

        assertFailsWith<IllegalStateException> { db.read {} }
        assertEquals(SyntheticSeed.standard.chapters.size, withLibrary(path) { it.counts() }.chapters)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
