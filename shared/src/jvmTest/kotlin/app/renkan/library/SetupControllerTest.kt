package app.renkan.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.rawExecute
import app.renkan.library.storage.useThenClose
import app.renkan.library.storage.withLibrary
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SetupControllerTest {
    @Test
    fun anEmptyLibraryGetsOneReadAndOneWelcome() = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                var reads = 0
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val setup = SetupController({
                    reads++
                    entered.complete(Unit)
                    release.await()
                    db
                }, this)
                val first = setup.load()
                try {
                    entered.await()
                    assertEquals(SetupState.Loading, setup.state.value)
                    setup.load()
                } finally {
                    release.complete(Unit)
                }
                first.join()
                setup.load().join()
                assertEquals(1, reads)
                assertEquals(SetupState.Welcome, setup.state.value)
            }
        }
    }

    @Test
    fun existingContentAndNotificationHistoryDoNotCompleteSetup() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write {
                it.createCategory("Reading")
                it.settings[DeviceSetting.NotificationsRequested] = true
            }
            assertFalse(db.read { it.imports.isFresh() })
        }
        assertNextLaunch(path, SetupState.Welcome)
    }

    @Test
    fun anUpgradeKeepsTheCompletionKey() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(
            path,
            "DROP TABLE edition_reading_layout",
            "ALTER TABLE offline_copy DROP COLUMN eligible_since",
            "ALTER TABLE chapter_completion DROP COLUMN rereading",
            "PRAGMA user_version = 22",
            "INSERT INTO device_setting VALUES ('setup_completed', 'true')",
        )
        assertNextLaunch(path, SetupState.Bypassed)
    }

    @Test
    fun anUnavailableDatabaseLeavesTheLibraryInChargeForThisLaunch() = runBlocking {
        var reads = 0
        val setup = SetupController({
            reads++
            throw IOException()
        }, this)
        setup.load().join()
        setup.load().join()
        assertEquals(SetupState.Bypassed, setup.state.value)
        assertEquals(1, reads)
    }

    @Test
    fun aFailedWriteDismissesOnlyForThisLaunch() = dismissWithFailure(committed = false)

    @Test
    fun aLostAcknowledgementDoesNotReplayTheWelcome() = dismissWithFailure(committed = true)

    @Test
    fun doubleTapRecordsOnceBeforeLaunchAndDoesNotCompleteSetup() = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val setup = SetupController({ db }, this)
                setup.load().join()
                var launches = 0
                val first = assertNotNull(setup.requestNotifications({ true }) {
                    assertEquals(1L, db.changes.value)
                    launches++
                })
                assertNull(setup.requestNotifications({ true }) { launches++ })
                first.join()
                assertEquals(1, launches)
                assertTrue(db.read { it.settings[DeviceSetting.NotificationsRequested] })
                assertFalse(db.read { it.settings[DeviceSetting.SetupCompleted] })
                assertEquals(NotificationAttempt.Recorded, setup.notificationAttempt.value)
                assertNull(setup.requestNotifications({ true }) { launches++ })
                val reopened = SetupController({ db }, this)
                reopened.load().join()
                assertEquals(NotificationAttempt.Recorded, reopened.notificationAttempt.value)
                assertNull(reopened.requestNotifications({ true }) { launches++ })
            }
        }
    }

    @Test
    fun aGrantOrPausedActivityAtTheTapDoesNotRecordAnAttempt() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, this)
                setup.load().join()
                assertNull(setup.requestNotifications({ false }) { error("Unexpected request") })
                assertFalse(db.read { it.settings[DeviceSetting.NotificationsRequested] })
                assertEquals(NotificationAttempt.Ready, setup.notificationAttempt.value)
                var launched = false
                assertNotNull(setup.requestNotifications({ true }) { launched = true }).join()
                assertTrue(launched)
            }
        }
    }

    @Test
    fun twoActivitiesThatReadTheSameHistoryCannotBothLaunch() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val first = SetupController({ db }, this)
                val second = SetupController({ db }, this)
                first.load().join()
                second.load().join()
                var launches = 0
                val one = assertNotNull(first.requestNotifications({ true }) { launches++ })
                val two = assertNotNull(second.requestNotifications({ true }) { launches++ })
                one.join()
                two.join()
                assertEquals(1, launches)
                assertEquals(NotificationAttempt.Recorded, first.notificationAttempt.value)
                assertEquals(NotificationAttempt.Recorded, second.notificationAttempt.value)
            }
        }
    }

    @Test
    fun rotationOrAGrantDuringSaveInvalidatesTheOriginalRequest() = interruptAttempt { false }

    @Test
    fun leavingSetupDuringSaveSuppressesTheRequest() = interruptAttempt {
        it.defer()
        true
    }

    private fun interruptAttempt(interrupt: (SetupController) -> Boolean) = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var saving = false
                val setup = SetupController({
                    if (saving) {
                        entered.complete(Unit)
                        release.await()
                    }
                    db
                }, this)
                setup.load().join()
                saving = true
                var eligible = true
                var launches = 0
                val job = assertNotNull(setup.requestNotifications({ eligible }) { launches++ })
                try {
                    entered.await()
                    assertEquals(NotificationAttempt.Saving, setup.notificationAttempt.value)
                    eligible = interrupt(setup)
                    assertNull(setup.requestNotifications({ true }) { launches++ })
                } finally {
                    release.complete(Unit)
                }
                job.join()
                assertTrue(db.read { it.settings[DeviceSetting.NotificationsRequested] })
                assertEquals(NotificationAttempt.Recorded, setup.notificationAttempt.value)
                assertEquals(0, launches)
            }
        }
    }

    @Test
    fun aCancelledScopeCannotLeaveAnAttemptSaving() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val owner = Job()
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + owner))
                setup.load().join()
                owner.cancelAndJoin()
                setup.requestNotifications({ true }) { failLaunch() }?.join()
                assertEquals(NotificationAttempt.Ready, setup.notificationAttempt.value)
                assertFalse(db.read { it.settings[DeviceSetting.NotificationsRequested] })
            }
        }
    }

    @Test
    fun cancellingBeforeTheWriteLeavesTheNextTapAvailable() = libraryTest { path ->
        withLibrary(path) { db ->
            withTimeout(10_000) {
                val entered = CompletableDeferred<Unit>()
                var block = false
                val setup = SetupController({
                    if (block) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    db
                }, this)
                setup.load().join()
                block = true
                val job = assertNotNull(setup.requestNotifications({ true }) { failLaunch() })
                entered.await()
                job.cancelAndJoin()
                assertEquals(NotificationAttempt.Ready, setup.notificationAttempt.value)
                assertFalse(db.read { it.settings[DeviceSetting.NotificationsRequested] })
                block = false
                var launches = 0
                assertNotNull(setup.requestNotifications({ true }) { launches++ }).join()
                assertEquals(1, launches)
            }
        }
    }

    @Test
    fun cancellationDuringCommitReadsBackTheAttemptWithoutLaunching() = libraryTest { path ->
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            withTimeout(10_000) {
                val owner = Job()
                val setup = SetupController({ db }, CoroutineScope(coroutineContext + owner))
                setup.load().join()
                driver.onCommit = { statement ->
                    owner.cancel()
                    statement.step()
                }
                val job = assertNotNull(setup.requestNotifications({ true }) { failLaunch() })
                job.join()
                assertTrue(job.isCancelled)
                assertTrue(db.read { it.settings[DeviceSetting.NotificationsRequested] })
                assertEquals(NotificationAttempt.Recorded, setup.notificationAttempt.value)
            }
        }
    }

    private fun failLaunch(): Nothing = throw AssertionError("Unexpected notification request")

    @Test
    fun aFailedAttemptWriteLeavesSettingsAndSkipAvailable() = uncertainAttempt(committed = false)

    @Test
    fun aLostAttemptCommitReplyIsReadBackWithoutLaunching() = uncertainAttempt(committed = true)

    private fun uncertainAttempt(committed: Boolean) = libraryTest { path ->
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            coroutineScope {
                val setup = SetupController({ db }, this)
                setup.load().join()
                driver.failNextCommit(committed)
                var launches = 0
                assertNotNull(setup.requestNotifications({ true }) { launches++ }).join()
                assertEquals(1, driver.failures)
                assertEquals(0, launches)
                assertEquals(if (committed) NotificationAttempt.Recorded else NotificationAttempt.Unavailable, setup.notificationAttempt.value)
                assertNull(setup.requestNotifications({ true }) { launches++ })
                setup.dismiss()
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] })
            assertEquals(committed, db.read { it.settings[DeviceSetting.NotificationsRequested] })
        }
    }

    @Test
    fun anUnavailableLauncherDoesNotTrapTheReader() = libraryTest { path ->
        withLibrary(path) { db ->
            coroutineScope {
                val setup = SetupController({ db }, this)
                setup.load().join()
                assertNotNull(setup.requestNotifications({ true }) { throw IllegalStateException() }).join()
                assertEquals(NotificationAttempt.Recorded, setup.notificationAttempt.value)
                setup.dismiss()
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
        }
    }

    private fun dismissWithFailure(committed: Boolean) = libraryTest { path ->
        val driver = CommitDriver()
        LibraryDatabase.open(path, driver, PackageFormat.Apk).useThenClose { db ->
            coroutineScope {
                val setup = SetupController({ db }, this)
                setup.load().join()
                assertEquals(SetupState.Welcome, setup.state.value)
                driver.failNextCommit(committed)
                setup.dismiss()
                assertEquals(SetupState.Bypassed, setup.state.value)
                setup.dismiss()
                setup.load().join()
                assertEquals(SetupState.Bypassed, setup.state.value)
            }
            assertEquals(1, driver.failures)
        }
        assertNextLaunch(path, if (committed) SetupState.Bypassed else SetupState.Welcome)
    }

    private suspend fun assertNextLaunch(path: String, expected: SetupState) = withLibrary(path) { db ->
        coroutineScope {
            val setup = SetupController({ db }, this)
            setup.load().join()
            assertEquals(expected == SetupState.Bypassed, db.read { it.settings[DeviceSetting.SetupCompleted] })
            assertEquals(expected, setup.state.value)
        }
    }

    private class CommitDriver : SQLiteDriver {
        @Volatile var onCommit: ((SQLiteStatement) -> Boolean)? = null
        @Volatile var failures = 0

        fun failNextCommit(committed: Boolean) {
            onCommit = { statement ->
                if (committed) statement.step()
                failures++
                throw IOException("Commit outcome unknown")
            }
        }

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = db.prepare(sql)
                    if (sql != "COMMIT") return statement
                    val commit = onCommit ?: return statement
                    onCommit = null
                    return object : SQLiteStatement by statement {
                        override fun step(): Boolean = commit(statement)
                    }
                }
            }
        }
    }
}
