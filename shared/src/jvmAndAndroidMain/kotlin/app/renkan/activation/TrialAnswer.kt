package app.renkan.activation

import app.renkan.catalog.CatalogLimits
import app.renkan.catalog.SourceId
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * A [TrialReport] as the bytes that leave the process of a trial. Untrusted code runs where they are
 * written, so [decode] accepts only a whole report within its limits, and nothing after it.
 */
internal object TrialAnswer {
    const val MAX_NAME = 100
    private const val MAX_TEXT = 300

    /** More than [encode] writes for the most sources and modules [decode] accepts. */
    const val MAX_BYTES = 1024 * 1024

    private const val STARTED = 1
    private const val INCOMPATIBLE = 2
    private const val FAILED = 3

    fun encode(report: TrialReport): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            when (val outcome = report.outcome) {
                is TrialOutcome.Started -> {
                    writeByte(STARTED)
                    writeEach(outcome.sources) {
                        writeLong(it.id.value)
                        writeUTF(it.name.take(MAX_NAME))
                        // One too long to compare stays too long, so it is refused and not mistaken for a shorter one.
                        writeUTF(it.language.take(MAX_NAME + 1))
                    }
                }
                is TrialOutcome.Incompatible -> {
                    writeByte(INCOMPATIBLE)
                    writeUTF(outcome.missing.take(MAX_TEXT))
                }
                is TrialOutcome.Failed -> {
                    writeByte(FAILED)
                    writeUTF(outcome.reason.take(MAX_TEXT))
                }
                is TrialOutcome.RuntimeFailed, TrialOutcome.Died, TrialOutcome.TimedOut, TrialOutcome.Unavailable -> error("Only Renkan finds this out.")
            }
            writeEach(report.modules) {
                writeUTF(it.name)
                writeInt(it.api)
                writeInt(it.lowestApi)
            }
            writeEach(report.lookups) {
                writeUTF(it.name)
                writeByte(it.answer.ordinal)
            }
        }
        return bytes.toByteArray()
    }

    /** Reads what [encode] wrote, or returns null when [bytes] are anything else. */
    fun decode(bytes: ByteArray): TrialReport? = try {
        DataInputStream(bytes.inputStream()).run {
            val outcome = when (readByte().toInt()) {
                STARTED -> TrialOutcome.Started(readEach(CatalogLimits().maxSourcesPerPackage) { ProvidedSource(SourceId(readLong()), shown(MAX_NAME), exact()) })
                INCOMPATIBLE -> TrialOutcome.Incompatible(shown(MAX_TEXT))
                FAILED -> TrialOutcome.Failed(shown(MAX_TEXT))
                else -> throw IOException("Unknown outcome")
            }
            val modules = readEach(RuntimeRegistration.MAX_MODULES) {
                RuntimeModule(exact(), readInt(), readInt()).also { if (it.name.isEmpty() || it.api < 1) throw IOException("No module") }
            }
            val lookups = readEach(RuntimeRegistration.MAX_MODULES) {
                ModuleLookup(exact(), ModuleAnswer.entries.getOrNull(readByte().toInt()) ?: throw IOException("Unknown answer"))
            }
            if (read() == -1) TrialReport(outcome, modules, lookups) else null
        }
    } catch (_: IOException) {
        null
    }

    private fun <T> DataOutputStream.writeEach(items: List<T>, write: DataOutputStream.(T) -> Unit) {
        writeInt(items.size)
        items.forEach { write(it) }
    }

    private fun <T> DataInputStream.readEach(limit: Int, item: DataInputStream.() -> T): List<T> {
        val count = readInt()
        if (count !in 0..limit) throw IOException("Too many")
        return List(count) { item() }
    }

    /** Text that is only shown. */
    private fun DataInputStream.shown(limit: Int): String {
        val text = readUTF()
        if (text.length > limit) throw IOException("Too long")
        return text.map { if (it.isISOControl()) ' ' else it }.joinToString("")
    }

    /** Text that is compared, so it is either as the code gave it or refused. */
    private fun DataInputStream.exact(): String {
        val text = readUTF()
        if (text.length > MAX_NAME || text.any { it.isISOControl() }) throw IOException("Not comparable")
        return text
    }
}
