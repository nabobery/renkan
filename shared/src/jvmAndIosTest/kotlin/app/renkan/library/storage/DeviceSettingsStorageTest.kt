package app.renkan.library.storage

import app.renkan.backup.AndroidBackupApp
import app.renkan.backup.ExportChoices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
            for (key in listOf("refresh_interval", "", "Unmetered_only", "unmetered_only ")) {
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
    fun backupsCopiesAndExportsLeaveSettingsAndRulesOut() = libraryTest { path ->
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
                it.settings.setOnlyUnmetered(exported, true)
                it.settings.setOnlyUnmetered(local, true)
            }

            assertEquals(rows, db.backupSnapshot(limits, BackupSelection(notes = true, searches = true)))
            assertEquals(exports, AndroidBackupApp.entries.map { requireNotNull(export().prepare(it, choices)).snapshot })
        }
    }
}
