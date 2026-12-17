package app.renkan.backup

/**
 * Bounds on one backup. Every length and count is checked against them before anything is allocated
 * for it. The decoded result stays in memory. Generated files close to the defaults held 148 MB with
 * 495,000 chapters and 134 MB of plain text on the desktop, and text in other scripts can take twice
 * as much. The caller reserves memory before decoding and passes lower limits where it has less.
 */
data class BackupLimits(
    val maxCompressedBytes: Long = 64L * 1024 * 1024,
    val maxInflatedBytes: Long = 128L * 1024 * 1024,
    /** Records and repeated values together. */
    val maxRecords: Int = 500_000,
    /** A decoded series takes far more memory than its shortest encoding. */
    val maxSeries: Int = 50_000,
    /** Encoded bytes of one series with everything it holds. */
    val maxSeriesBytes: Int = 32 * 1024 * 1024,
    /** UTF-8 bytes of one text. */
    val maxTextBytes: Int = 256 * 1024,
    /**
     * Messages inside one another, counting the backup itself. In an Aidoku backup, objects and lists, of
     * which it allows at most six however high this is.
     */
    val maxDepth: Int = 4,
) {
    init {
        require(maxCompressedBytes > 0 && maxInflatedBytes > 0 && maxSeriesBytes > 0 && maxTextBytes > 0 && maxDepth > 0)
        require(maxRecords >= 0 && maxSeries >= 0)
    }
}

/** Inflated backup bytes. Whoever opened the underlying stream closes it. */
fun interface BackupInput {
    /** Reads 1 to [count] bytes into [into] from [offset], or returns -1 at the verified end. */
    fun read(into: ByteArray, offset: Int, count: Int): Int
}

/** How an Android backup was stored, which decides whether damage to it shows. */
enum class BackupEncoding {
    /** No checksum. A file cut between two records decodes as a smaller backup. */
    Protobuf,

    /** Read to its end, with a matching checksum and size. */
    VerifiedGzip,
}

sealed interface BackupDecoding {
    data class Decoded(val snapshot: ImportSnapshot, val report: MappingReport, val encoding: BackupEncoding = BackupEncoding.Protobuf) : BackupDecoding

    /** Show and apply only what [report] does not exclude. */
    data class AidokuDecoded(val snapshot: AidokuSnapshot, val report: AidokuReport) : BackupDecoding {

        /**
         * The library row at [position], or null when it is withheld. Its reading dates are null when the
         * backup hides them, so use this and not [snapshot] to show or apply the row.
         */
        fun visibleMembership(position: Int): AidokuMembership? {
            val row = requireNotNull(snapshot.library)[position]
            return when {
                report.excluded(BackupGroup.Library, position).isNotEmpty() -> null
                report.readingDates.isNotEmpty() -> row.copy(openedAt = null, readAt = null)
                else -> row
            }
        }
    }

    /**
     * The known apps read some of the fields differently. Decode again with the app the person names.
     * [choices] are the apps this file can be decoded as, so offer no other.
     */
    data class SourceAppNeeded(val evidence: Set<AppEvidence>, val choices: Set<AndroidBackupApp>) : BackupDecoding

    /** Nothing from a refused backup is usable. */
    data class Refused(val problem: BackupProblem) : BackupDecoding
}

/** What is wrong with a JSON or property list document, whatever it holds. */
enum class DocumentFault { Syntax, Structure, Truncated, TrailingData, TooDeep, BadText, BadNumber, BadKey, RepeatedKey }

enum class FieldFault { Missing, WrongType, InvalidValue, TextTooLong }

enum class AppEvidence { KomikkuFields, MihonNextUpdate, SyncFields }

/** Why a backup was refused. A [Record] problem names the kind of record and the field, never a value. */
sealed interface BackupProblem {
    data class CompressedTooLarge(val limit: Long) : BackupProblem
    data object UnsupportedGzip : BackupProblem
    data object CompressedTruncated : BackupProblem
    data object CorruptCompressedData : BackupProblem
    data object ChecksumMismatch : BackupProblem
    data object SizeMismatch : BackupProblem
    data object TrailingData : BackupProblem
    data class InflatedTooLarge(val limit: Long) : BackupProblem

    /** Starts like JSON, but is no Aidoku backup. Old versions of Tachiyomi wrote such files. */
    data object Json : BackupProblem

    /** Empty, or without a single field a backup defines. */
    data object NotABackup : BackupProblem

    /** The file holds fields the named app would drop, which could show hidden categories. */
    data object AppContradicted : BackupProblem

    /** Starts like XML or HTML, which no supported app exports. */
    data object UnsupportedMarkup : BackupProblem
    data object UnsupportedPropertyListVersion : BackupProblem

    /** Starts like JSON or a property list, and the caller does not read Aidoku backups. The rest was not read. */
    data object AidokuDisabled : BackupProblem
    data class MalformedDocument(val fault: DocumentFault) : BackupProblem

    /** A field of an Aidoku backup, named by Aidoku's own names and never by text from the file. */
    data class InvalidField(val record: String, val field: String, val fault: FieldFault) : BackupProblem
    data class TooManyRecords(val limit: Int) : BackupProblem
    data class TooManySeries(val limit: Int) : BackupProblem

    sealed interface Record : BackupProblem {
        val record: String
    }

    data class Truncated(override val record: String) : Record
    data class VarintTooLong(override val record: String) : Record
    data class InvalidFieldNumber(override val record: String) : Record
    data class UnsupportedWireType(override val record: String, val field: Int, val wireType: Int) : Record
    data class WrongWireType(override val record: String, val field: Int, val wireType: Int) : Record
    data class RepeatedField(override val record: String, val field: Int) : Record
    data class MissingField(override val record: String, val field: Int) : Record
    data class InvalidText(override val record: String, val field: Int) : Record
    data class InvalidValue(override val record: String, val field: Int) : Record
    data class TextTooLong(override val record: String, val field: Int, val limit: Int) : Record
    data class TooLarge(override val record: String, val limit: Int) : Record
    data class TooDeep(override val record: String, val limit: Int) : Record
}
