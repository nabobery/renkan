package app.renkan.library.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import app.renkan.activation.ActivationRecord
import app.renkan.activation.PackageApproval
import app.renkan.activation.Recovery
import app.renkan.activation.Sha256
import app.renkan.activation.recover
import app.renkan.activation.standing
import app.renkan.catalog.PackageFormat

/** Reads extension versions within a transaction. [requireActive] throws once the transaction has ended. */
internal open class SqlActivationReader(
    private val connection: SQLiteConnection,
    protected val format: PackageFormat = PackageFormat.Apk,
    private val requireActive: () -> Unit,
) : ActivationReader {

    override fun record(packageName: String): ActivationRecord = records(packageName)[packageName] ?: ActivationRecord()

    override fun records(): Map<String, ActivationRecord> = records(packageName = null)

    private fun records(packageName: String?): Map<String, ActivationRecord> {
        val records = LinkedHashMap<String, ActivationRecord>()
        list(
            """
            SELECT package_name, repository_id, signer, version_code, digest, role FROM extension_version WHERE ?1 IS NULL OR package_name = ?1
            UNION ALL
            SELECT package_name, repository_id, signer, version_code, digest, NULL FROM extension_probe WHERE ?1 IS NULL OR package_name = ?1
            ORDER BY package_name
            """,
            packageName,
        ) {
            val version = it.toApproval()
            val record = records[version.packageName] ?: ActivationRecord()
            records[version.packageName] = when (val role = it.textOrNull(5)) {
                null -> record.copy(probing = version)
                ACTIVE -> record.copy(active = version)
                LAST_GOOD -> record.copy(lastGood = version)
                else -> throw IllegalArgumentException("Unknown role $role")
            }
        }
        return records
    }

    private fun SQLiteStatement.toApproval() =
        PackageApproval(textOrNull(1)?.let(::RepositoryId), getText(0), Sha256(getText(2)), getLong(3), Sha256(getText(4)), format)

    protected fun <T> list(sql: String, vararg arguments: Any?, row: (SQLiteStatement) -> T): List<T> {
        requireActive()
        return connection.prepare(sql).use { statement ->
            statement.bindAll(*arguments)
            buildList { while (statement.step()) add(row(statement)) }
        }
    }

    protected companion object {
        const val ACTIVE = "active"
        const val LAST_GOOD = "last_good"
    }
}

/**
 * [settling] runs a change, ends the requests of sources that can no longer use what they did, and
 * keeps the transaction from committing when either fails.
 */
internal class SqlActivationWriter(connection: SQLiteConnection, format: PackageFormat, requireActive: () -> Unit, private val settling: (() -> Unit) -> Unit) :
    SqlActivationReader(connection, format, requireActive), ActivationWriter {

    override fun startProbe(candidate: PackageApproval, snapshot: Long) {
        require(candidate.format == format)
        val current = list(
            "SELECT 1 FROM source_repository WHERE id = ? AND enabled = 1 AND snapshot = ?",
            candidate.repositoryId?.value, snapshot,
        ) {}
        if (current.isEmpty()) stale("The repository was refreshed, turned off or removed meanwhile.")
        store(candidate.packageName, record(candidate.packageName).startProbe(candidate) ?: stale("Another version is being tried."))
    }

    override fun activate(candidate: PackageApproval) {
        val permitted = list(
            "SELECT signing_key FROM source_repository WHERE id = ? AND enabled = 1",
            candidate.repositoryId?.value,
        ) { it.textOrNull(0) }.any { it.equals(candidate.signer.hex, ignoreCase = true) }
        if (!permitted) stale("The repository was turned off, removed or states another signing key.")
        store(candidate.packageName, record(candidate.packageName).probeSucceeded(candidate) ?: stale("The trial of this version has ended."))
    }

    override fun abandonProbe(candidate: PackageApproval) {
        record(candidate.packageName).probeFailed(candidate)?.let { store(candidate.packageName, it) }
    }

    override fun recover(damaged: Set<Sha256>, unreadable: Set<Sha256>): Map<String, Recovery> {
        val enabled = list("SELECT id FROM source_repository WHERE enabled = 1") { RepositoryId(it.getText(0)) }.toSet()
        return records().mapValues { (packageName, record) ->
            val recovery = record.recover { it.standing(enabled, if (it == record.active) damaged else damaged + unreadable) }
            if (recovery.record != record) store(packageName, recovery.record)
            recovery
        }
    }

    override fun remove(packageName: String) = store(packageName, ActivationRecord())

    private fun store(packageName: String, record: ActivationRecord) = settling {
        execute("DELETE FROM extension_version WHERE package_name = ?", packageName)
        execute("DELETE FROM extension_probe WHERE package_name = ?", packageName)
        record.active?.let { execute("INSERT INTO extension_version VALUES (?, '$ACTIVE', ?, ?, ?, ?)", *it.columns()) }
        record.lastGood?.let { execute("INSERT INTO extension_version VALUES (?, '$LAST_GOOD', ?, ?, ?, ?)", *it.columns()) }
        record.probing?.let { execute("INSERT INTO extension_probe VALUES (?, ?, ?, ?, ?)", *it.columns()) }
    }

    private fun PackageApproval.columns(): Array<Any?> = arrayOf(packageName, repositoryId?.value, signer.hex, versionCode, digest.hex)

    private fun execute(sql: String, vararg arguments: Any?) {
        list(sql, *arguments) {}
    }

    private fun stale(message: String): Nothing {
        val failure = LibraryStaleStateException(message)
        settling { throw failure }
        throw failure
    }
}
