package app.renkan.library

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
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
import kotlinx.coroutines.CompletableDeferred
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

    private fun dismissWithFailure(committed: Boolean) = libraryTest { path ->
        val driver = FailingCommit(committed)
        LibraryDatabase.open(path, driver).useThenClose { db ->
            coroutineScope {
                val setup = SetupController({ db }, this)
                setup.load().join()
                assertEquals(SetupState.Welcome, setup.state.value)
                driver.armed = true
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

    private class FailingCommit(val committed: Boolean) : SQLiteDriver {
        @Volatile var armed = false
        @Volatile var failures = 0

        override fun open(fileName: String): SQLiteConnection {
            val db = BundledSQLiteDriver().open(fileName)
            return object : SQLiteConnection by db {
                override fun prepare(sql: String): SQLiteStatement {
                    val statement = db.prepare(sql)
                    if (!armed || sql != "COMMIT") return statement
                    return object : SQLiteStatement by statement {
                        override fun step(): Boolean {
                            if (committed) statement.step()
                            failures++
                            throw IOException("Commit outcome unknown")
                        }
                    }
                }
            }
        }
    }
}
