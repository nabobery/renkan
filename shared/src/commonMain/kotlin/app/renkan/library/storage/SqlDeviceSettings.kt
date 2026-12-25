package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement

/** Reads this device's settings within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlDeviceSettingsReader(
    private val connection: SQLiteConnection,
    private val requireActive: () -> Unit,
) : DeviceSettingsReader {

    override fun <T> get(setting: DeviceSetting<T>): T =
        list("SELECT value FROM device_setting WHERE key = ?", setting.key) { it.getText(0) }.singleOrNull()
            ?.let(setting::decode) ?: setting.default

    override fun onlyUnmetered(editionId: EditionId): Boolean =
        list("SELECT only_unmetered FROM download_rule WHERE edition_id = ?", editionId.value) { it.getLong(0) == 1L }.singleOrNull() ?: false

    override fun newChapters(editionId: EditionId): NewChapterRule =
        list("SELECT new_chapters FROM download_rule WHERE edition_id = ?", editionId.value) { row ->
            NewChapterRule.entries.first { it.code == row.getText(0) }
        }.singleOrNull() ?: NewChapterRule.Off

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected fun execute(sql: String, vararg arguments: Any?) {
        requireActive()
        connection.prepare(sql.trimIndent()).use { statement ->
            statement.bindAll(*arguments)
            statement.step()
        }
    }
}

/** Writes this device's settings. A failure of any statement makes the whole transaction roll back, through [guard]. */
internal class SqlDeviceSettingsWriter(
    connection: SQLiteConnection,
    requireActive: () -> Unit,
    private val guard: WriteGuard,
) : SqlDeviceSettingsReader(connection, requireActive), DeviceSettingsWriter {

    override fun <T> set(setting: DeviceSetting<T>, value: T) = store(setting.key, setting.encode(value))

    /** Stores [value] under [key], which must name one of [DeviceSetting.all]. */
    fun store(key: String, value: String) = guard.run {
        require(DeviceSetting.all.any { it.key == key }) { "Unknown device setting." }
        execute("INSERT INTO device_setting (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = excluded.value", key, value)
    }

    override fun setOnlyUnmetered(editionId: EditionId, onlyUnmetered: Boolean) = guard.run {
        requireInLibrary(editionId)
        execute(
            """
            INSERT INTO download_rule (edition_id, only_unmetered) VALUES (?, ?)
            ON CONFLICT (edition_id) DO UPDATE SET only_unmetered = excluded.only_unmetered
            """,
            editionId.value, if (onlyUnmetered) 1 else 0,
        )
    }

    override fun setNewChapters(editionId: EditionId, rule: NewChapterRule) = guard.run {
        requireInLibrary(editionId)
        execute(
            """
            INSERT INTO download_rule (edition_id, only_unmetered, new_chapters) VALUES (?, 0, ?)
            ON CONFLICT (edition_id) DO UPDATE SET new_chapters = excluded.new_chapters
            """,
            editionId.value, rule.code,
        )
    }

    private fun requireInLibrary(editionId: EditionId) {
        val inLibrary = list(
            "SELECT e.removed_at IS NULL AND $EDITION_ADDED FROM edition e WHERE e.id = ?",
            editionId.value,
        ) { it.getLong(0) == 1L }.singleOrNull() ?: throw LibraryStaleStateException("The library has no edition $editionId.")
        if (!inLibrary) throw LibraryStaleStateException("The edition is not in the library.")
    }
}
