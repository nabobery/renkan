package app.renkan.source

import java.time.Instant
import kotlin.jvm.optionals.getOrNull
import kotlin.streams.asSequence

/** One process as the system's process table shows it. Its ID and start time together name it, even after the ID is reused. */
internal data class ProcessFacts(val pid: Long, val start: Instant, val command: String)

/** The system's process table, as far as Renkan's own user can read it. */
internal interface ProcessTable {
    /** The process with [pid] now, or null when there is none or it cannot be read. */
    fun find(pid: Long): ProcessFacts?

    /** Every readable process whose executable is [command]. */
    fun running(command: String): List<ProcessFacts>

    /** Ends [process] without asking it, if [pid][ProcessFacts.pid] still names that process. */
    fun kill(process: ProcessFacts)
}

/** The table through [ProcessHandle], which reads the public `sysctl` process table on macOS. Start times have millisecond precision. */
internal object SystemProcessTable : ProcessTable {
    override fun find(pid: Long): ProcessFacts? = ProcessHandle.of(pid).getOrNull()?.facts()

    override fun running(command: String): List<ProcessFacts> =
        ProcessHandle.allProcesses().use { all -> all.asSequence().mapNotNull { it.facts() }.filter { it.command == command }.toList() }

    override fun kill(process: ProcessFacts) {
        // The handle keeps the start time it found, and destroying it checks that time again.
        ProcessHandle.of(process.pid).getOrNull()?.takeIf { it.facts() == process }?.destroyForcibly()
    }

    private fun ProcessHandle.facts(): ProcessFacts? {
        val info = info()
        val start = info.startInstant().getOrNull() ?: return null
        val command = info.command().getOrNull() ?: return null
        return ProcessFacts(pid(), start, command)
    }
}
