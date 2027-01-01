package app.renkan.library.storage

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.ExportChoices
import app.renkan.library.downloads.Retention
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class DeviceSettingsStorageTest {
    private val at = Instant.fromEpochSeconds(1_000)

    private suspend fun LibraryDatabase.add(name: String = "Rules"): EditionId = write {
        it.importEdition(
            LocalEditionImport(
                seriesTitle = name,
                editionName = null,
                containerReference = name,
                chapters = listOf(LocalChapterImport("$name/1.cbz", "1", null, pagesNamed("1.png"))),
            ),
        ).editionId
    }

    private fun stored(path: String) = withRawConnection(path) { it.rows("SELECT key, value FROM device_setting ORDER BY key") }

    @Test
    fun setupAndNotificationHistoryAreIndependentAndLeaveRestoreAvailable() = libraryTest { path ->
        withLibrary(path) { db ->
            assertFalse(db.read { it.settings[DeviceSetting.SetupCompleted] })
            assertFalse(db.read { it.settings[DeviceSetting.NotificationsRequested] })
            db.write { it.settings[DeviceSetting.NotificationsRequested] = true }
        }
        withLibrary(path) { db ->
            assertFalse(db.read { it.settings[DeviceSetting.SetupCompleted] })
            assertTrue(db.read { it.settings[DeviceSetting.NotificationsRequested] })
            db.write { it.settings[DeviceSetting.SetupCompleted] = true }
        }
        withLibrary(path) { db ->
            assertTrue(db.read { it.settings[DeviceSetting.SetupCompleted] && it.settings[DeviceSetting.NotificationsRequested] })
            assertTrue(db.read { it.imports.isFresh() })
        }
        assertEquals(listOf("notifications_requested|true", "setup_completed|true"), stored(path))
    }

    @Test
    fun settingsWithoutRowsHaveTheirDefaults() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add()
            assertTrue(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertFalse(db.read { it.settings[DeviceSetting.DownloadsPaused] })
            assertFalse(db.read { it.settings.onlyUnmetered(edition) })
        }
        assertEquals(emptyList(), stored(path))
        assertEquals(0, withRawConnection(path) { it.long("SELECT count(*) FROM download_rule") })
    }

    @Test
    fun settingsAreKeptAcrossReopening() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write {
                it.settings[DeviceSetting.UnmeteredOnly] = false
                it.settings[DeviceSetting.DownloadsPaused] = true
            }
        }
        assertEquals(listOf("downloads_paused|true", "unmetered_only|false"), stored(path))

        withLibrary(path) { db ->
            assertFalse(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertTrue(db.read { it.settings[DeviceSetting.DownloadsPaused] })
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = true }
            assertTrue(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
        }
        assertEquals(listOf("downloads_paused|true", "unmetered_only|true"), stored(path))
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun theWriterRefusesKeysItDoesNotKnow() = libraryTest { path ->
        withLibrary(path) { db ->
            db.write { it.settings[DeviceSetting.DownloadsPaused] = true }
            for (key in listOf("refresh_every", "", "Unmetered_only", "unmetered_only ", "Refresh_interval")) {
                assertFailsWith<IllegalArgumentException>(key) {
                    db.write { (it.settings as SqlDeviceSettingsWriter).store(key, "true") }
                }
            }
            db.write { (it.settings as SqlDeviceSettingsWriter).store("unmetered_only", "false") }
        }
        assertEquals(listOf("downloads_paused|true", "unmetered_only|false"), stored(path))
    }

    @Test
    fun aValueThatCannotBeReadHasTheDefault() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(path, "INSERT INTO device_setting VALUES ('unmetered_only', 'maybe'), ('downloads_paused', 'TRUE')")

        withLibrary(path) { db ->
            assertTrue(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertFalse(db.read { it.settings[DeviceSetting.DownloadsPaused] })
            db.write { it.settings[DeviceSetting.UnmeteredOnly] = false }
            assertFalse(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
        }
        assertEquals(listOf("downloads_paused|TRUE", "unmetered_only|false"), stored(path))
    }

    @Test
    fun readerWindowBoundsAreKeptAcrossReopeningAndAnUnreadableOneIsForgotten() = libraryTest { path ->
        withLibrary(path) { db ->
            assertEquals(null, db.read { it.settings[DeviceSetting.ReaderWindowBounds] })
            db.write { it.settings[DeviceSetting.ReaderWindowBounds] = WindowBounds(-1280, 24, 720, 900) }
        }
        assertEquals(listOf("reader_window_bounds|-1280,24,720,900"), stored(path))
        withLibrary(path) { db ->
            assertEquals(WindowBounds(-1280, 24, 720, 900), db.read { it.settings[DeviceSetting.ReaderWindowBounds] })
        }
        rawExecute(path, "UPDATE device_setting SET value = '-2147483648,-2147483648,2147483647,2147483647' WHERE key = 'reader_window_bounds'")
        withLibrary(path) { db ->
            assertEquals(WindowBounds(Int.MIN_VALUE, Int.MIN_VALUE, Int.MAX_VALUE, Int.MAX_VALUE), db.read { it.settings[DeviceSetting.ReaderWindowBounds] })
        }
        val long = "1,".repeat(50_000) + "1"
        for (unreadable in listOf(long, "-2147483649,2,720,900", "", "1,2,3", "1,2,0,900", "1,2,720,-1", "1,2,720,900,5", "01,2,720,900", "a,2,720,900", " 1,2,720,900")) {
            rawExecute(path, "UPDATE device_setting SET value = '$unreadable' WHERE key = 'reader_window_bounds'")
            withLibrary(path) { db -> assertEquals(null, db.read { it.settings[DeviceSetting.ReaderWindowBounds] }, unreadable) }
        }
    }

    @Test
    fun rowsAKeyNoLongerKnownDoNotChangeKnownSettings() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(path, "INSERT INTO device_setting VALUES ('retired', 'false')")

        withLibrary(path) { db -> assertTrue(db.read { it.settings[DeviceSetting.UnmeteredOnly] }) }
        assertEquals(listOf("retired|false"), stored(path))
    }

    @Test
    fun aFailedWriteKeepsNoSetting() = libraryTest { path ->
        withLibrary(path) { db ->
            assertFailsWith<IllegalStateException> {
                db.write {
                    it.settings[DeviceSetting.DownloadsPaused] = true
                    error("later step failed")
                }
            }
            assertFalse(db.read { it.settings[DeviceSetting.DownloadsPaused] })
        }
        assertEquals(emptyList(), stored(path))
    }

    @Test
    fun aTitleRuleIsKeptPerEdition() = libraryTest { path ->
        withLibrary(path) { db ->
            val strict = db.add("Strict")
            val other = db.add("Other")
            db.write { it.settings.setOnlyUnmetered(strict, true) }

            assertTrue(db.read { it.settings.onlyUnmetered(strict) })
            assertFalse(db.read { it.settings.onlyUnmetered(other) })

            db.write { it.settings.setOnlyUnmetered(strict, false) }
            assertFalse(db.read { it.settings.onlyUnmetered(strict) })
            db.write { it.settings.setOnlyUnmetered(strict, true) }
        }
        withLibrary(path) { db ->
            val (strict, other) = db.read { r -> r.series().flatMap { r.editions(it.id) }.map { it.id } }
            assertTrue(db.read { it.settings.onlyUnmetered(strict) })
            assertFalse(db.read { it.settings.onlyUnmetered(other) })
        }
        assertEquals(1, withRawConnection(path) { it.long("SELECT count(*) FROM download_rule") })
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aTitleRuleOutlivesRemovingItsEditionAndReturnsWithIt() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add()
            db.write { it.settings.setOnlyUnmetered(edition, true) }

            db.write { it.removeEdition(edition, at) }
            assertTrue(db.read { it.settings.onlyUnmetered(edition) })
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setOnlyUnmetered(edition, false) } }

            db.write { it.restoreEdition(edition) }
            assertTrue(db.read { it.settings.onlyUnmetered(edition) })
        }
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun refreshSettingsHaveTheirDefaultsAndKeepEveryInterval() = libraryTest { path ->
        withLibrary(path) { db ->
            assertEquals(RefreshInterval.Off, db.read { it.settings[DeviceSetting.RefreshSchedule] })
            assertTrue(db.read { it.settings[DeviceSetting.RefreshUnmeteredOnly] })
            assertTrue(db.read { it.settings[DeviceSetting.RefreshBatteryNotLow] })
            assertEquals(RefreshInterval.Daily, RefreshInterval.whenTurnedOn)
            assertEquals(null, RefreshInterval.Off.every)
            assertEquals(listOf(12L, 24L, 48L, 72L, 168L), RefreshInterval.entries.mapNotNull { it.every?.inWholeHours })
        }
        assertEquals(emptyList(), stored(path))

        for (interval in RefreshInterval.entries) {
            withLibrary(path) { db -> db.write { it.settings[DeviceSetting.RefreshSchedule] = interval } }
            withLibrary(path) { db -> assertEquals(interval, db.read { it.settings[DeviceSetting.RefreshSchedule] }) }
        }
        assertEquals(listOf("refresh_interval|7d"), stored(path))
        withLibrary(path) { db ->
            db.write {
                it.settings[DeviceSetting.RefreshUnmeteredOnly] = false
                it.settings[DeviceSetting.RefreshBatteryNotLow] = false
            }
        }
        assertEquals(listOf("refresh_battery_not_low|false", "refresh_interval|7d", "refresh_unmetered_only|false"), stored(path))
        withLibrary(path) { db ->
            assertTrue(db.read { it.settings[DeviceSetting.UnmeteredOnly] })
            assertFalse(db.read { it.settings[DeviceSetting.RefreshUnmeteredOnly] })
        }
    }

    @Test
    fun anUnreadableIntervalIsOff() = libraryTest { path ->
        withLibrary(path) {}
        rawExecute(path, "INSERT INTO device_setting VALUES ('refresh_interval', 'daily')")

        withLibrary(path) { db -> assertEquals(RefreshInterval.Off, db.read { it.settings[DeviceSetting.RefreshSchedule] }) }
        assertEquals(listOf("refresh_interval|daily"), stored(path))
    }

    @Test
    fun aNewChapterRuleIsKeptBesideTheNetworkRule() = libraryTest { path ->
        fun rules() = withRawConnection(path) { it.rows("SELECT only_unmetered, new_chapters FROM download_rule") }
        withLibrary(path) { db ->
            val edition = db.add()
            assertEquals(NewChapterRule.Off, db.read { it.settings.newChapters(edition) })

            db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }
            assertEquals(NewChapterRule.Queue, db.read { it.settings.newChapters(edition) })
            assertFalse(db.read { it.settings.onlyUnmetered(edition) })
        }
        assertEquals(listOf("0|queue"), rules())
        withLibrary(path) { db ->
            val edition = db.read { r -> r.series().flatMap { r.editions(it.id) }.single().id }
            db.write { it.settings.setOnlyUnmetered(edition, true) }
            assertEquals(NewChapterRule.Queue, db.read { it.settings.newChapters(edition) })
            db.write { it.settings.setNewChapters(edition, NewChapterRule.Off) }
            assertTrue(db.read { it.settings.onlyUnmetered(edition) })
        }
        assertEquals(listOf("1|off"), rules())
        assertEquals(emptyList(), integrityProblems(path))
    }

    @Test
    fun aNewChapterRuleOutlivesRemovingItsEditionAndIsRefusedOutsideTheLibrary() = libraryTest { path ->
        withLibrary(path) { db ->
            val edition = db.add()
            db.write { it.settings.setNewChapters(edition, NewChapterRule.Queue) }

            db.write { it.removeEdition(edition, at) }
            assertEquals(NewChapterRule.Queue, db.read { it.settings.newChapters(edition) })
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setNewChapters(edition, NewChapterRule.Off) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setNewChapters(EditionId("missing"), NewChapterRule.Queue) } }

            db.write { it.restoreEdition(edition) }
            assertEquals(NewChapterRule.Queue, db.read { it.settings.newChapters(edition) })
        }
        assertEquals(1, withRawConnection(path) { it.long("SELECT count(*) FROM download_rule") })
    }

    @Test
    fun rulesForEditionsOutsideTheLibraryAreRefused() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val outside = withLibrary(path) { db ->
            db.write { it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one")), ImportFixture.at) }.editionId
        }
        rawExecute(path, "UPDATE remote_edition SET added = 0")

        withLibrary(path) { db ->
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setOnlyUnmetered(EditionId("missing"), true) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setOnlyUnmetered(outside, true) } }
            assertFailsWith<LibraryStaleStateException> { db.write { it.settings.setNewChapters(outside, NewChapterRule.Queue) } }
            assertFalse(db.read { it.settings.onlyUnmetered(outside) })
        }
        assertEquals(0, withRawConnection(path) { it.long("SELECT count(*) FROM download_rule") })
    }

    @Test
    fun settingsCannotBeReadAfterTheirTransaction() = libraryTest { path ->
        withLibrary(path) { db ->
            val reader = db.read { it.settings }
            val writer = db.write { it.settings }
            assertFailsWith<IllegalStateException> { reader[DeviceSetting.UnmeteredOnly] }
            assertFailsWith<IllegalStateException> { writer[DeviceSetting.DownloadsPaused] = true }
        }
        assertEquals(emptyList(), stored(path))
    }

    @Test
    fun backupsCopiesAndExportsLeaveSettingsRulesAndReadingLayoutsOut() = libraryTest { path ->
        val profile = SourceLinkFixture.addSources(path).first()
        val ticket = SourceLinkFixture.ticket(path, profile)
        val limits = SnapshotLimits(rows = 500, textBytes = 50_000)
        val choices = ExportChoices(privatePaths = true, searches = true)
        withLibrary(path) { db ->
            val exported = db.write {
                it.remote.addEdition(ticket, SourceLinkFixture.listing(listOf("/one", "/two"), seriesKey = "/series"), ImportFixture.at)
            }.editionId
            val local = db.add()
            suspend fun export() = db.readExport(ExportScope.Library(profile), exportLimits())
            val rows = db.backupSnapshot(limits, BackupSelection(notes = true, searches = true))
            val exports = AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot }
            assertTrue(exports.all { it.series.single().chapters.size == 2 })

            db.write {
                it.settings[DeviceSetting.UnmeteredOnly] = false
                it.settings[DeviceSetting.DownloadsPaused] = true
                it.settings[DeviceSetting.SetupCompleted] = true
                it.settings[DeviceSetting.NotificationsRequested] = true
                it.settings[DeviceSetting.DownloadRetention] = Retention.LastPerTitle(3)
                it.settings.setOnlyUnmetered(exported, true)
                it.settings.setOnlyUnmetered(local, true)
                it.settings.setNewChapters(exported, NewChapterRule.Queue)
                it.settings[DeviceSetting.RefreshSchedule] = RefreshInterval.Daily
                it.setReadingLayout(exported, ReadingLayout(ReadingMode.TwoPages, ReadingDirection.RightToLeft))
                it.setReadingLayout(local, ReadingLayout(ReadingMode.SinglePage, ReadingDirection.TopToBottom))
            }

            assertEquals(rows, db.backupSnapshot(limits, BackupSelection(notes = true, searches = true)))
            assertEquals(exports, AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot })
        }
    }

    @Test
    fun downloadRetentionDefaultsToOffAndSurvivesReopening() = libraryTest { path ->
        val setting = DeviceSetting.DownloadRetention
        withLibrary(path) { db -> assertEquals(Retention.Off, db.read { it.settings[setting] }) }
        assertEquals(emptyList(), stored(path))
        for (rule in listOf(Retention.AfterDelay(7.days), Retention.LastPerTitle(2), Retention.Off)) {
            withLibrary(path) { db -> db.write { it.settings[setting] = rule } }
            withLibrary(path) { db -> assertEquals(rule, db.read { it.settings[setting] }) }
        }
    }

    @Test
    fun malformedDownloadRetentionCannotEnableDeletion() = libraryTest { path ->
        withLibrary(path) {}
        for (value in listOf("last:0", "last:-1", "last:01", "last:2147483648", "after:PT0S", "after:7d", "after:-PT1H", "unknown")) {
            rawExecute(path, "INSERT OR REPLACE INTO device_setting VALUES ('download_retention', '$value')")
            withLibrary(path) { db -> assertEquals(Retention.Off, db.read { it.settings[DeviceSetting.DownloadRetention] }, value) }
        }
    }
}
