package app.renkan.source

import java.time.Instant
import kotlin.jvm.optionals.getOrNull
import kotlin.streams.asSequence

/** A process by its ID and start time, which together name it even after the ID is reused. */
internal data class ProcessId(val pid: Long, val start: Instant)

/** One process as the system's process table shows it. */
internal data class ProcessFacts(val pid: Long, val start: Instant, val command: String) {
    val id: ProcessId get() = ProcessId(pid, start)
}

/** What one read of the process table says about one process ID. */
internal sealed interface Observation {
    /** A process holds the ID, and the table showed its start time and executable. */
    data class Running(val facts: ProcessFacts) : Observation

    /** No process holds the ID. */
    data object Absent : Observation

    /** A process holds the ID, but the table did not show all of its facts. */
    data object Unreadable : Observation
}

/** Whether a process Renkan recorded is still there, as far as one observation can tell. */
internal enum class Presence { Gone, Running, Unknown }

/**
 * A process that holds [expected]'s ID with another start time replaced it, so [expected] is gone. One with the
 * same start time and another executable is either the same process after an exec or a record that lies, and
 * settles nothing.
 */
internal fun Observation.presenceOf(expected: ProcessFacts): Presence = when (this) {
    Observation.Absent -> Presence.Gone
    Observation.Unreadable -> Presence.Unknown
    is Observation.Running -> when {
        facts == expected -> Presence.Running
        facts.start != expected.start -> Presence.Gone
        else -> Presence.Unknown
    }
}

/**
 * The processes of Renkan's own user that run one executable. [unreadable] holds that user's processes whose
 * executable the table did not show, which may run it too.
 */
internal data class Inventory(val matching: Set<ProcessId>, val unreadable: Set<ProcessId>) {
    val all: Set<ProcessId> get() = matching + unreadable
}

/** The system's process table, as far as Renkan's own user can read it. */
internal interface ProcessTable {
    fun observe(pid: Long): Observation

    /** Renkan's user's processes that run [command], or null when one of that user's processes showed no start time. */
    fun running(command: String): Inventory?

    /** Ends [process] without asking it, if [pid][ProcessFacts.pid] still names that process. */
    fun kill(process: ProcessFacts)
}

/** The table through [ProcessHandle], which reads the public `sysctl` process table on macOS. Start times have millisecond precision. */
internal object SystemProcessTable : ProcessTable {
    private val user: String? = ProcessHandle.current().info().user().getOrNull()

    override fun observe(pid: Long): Observation {
        val handle = ProcessHandle.of(pid).getOrNull() ?: return Observation.Absent
        return handle.facts()?.let(Observation::Running) ?: Observation.Unreadable
    }

    override fun running(command: String): Inventory? {
        val own = user ?: return null
        val matching = mutableSetOf<ProcessId>()
        val unreadable = mutableSetOf<ProcessId>()
        ProcessHandle.allProcesses().use { all ->
            for (handle in all.asSequence()) {
                val info = handle.info()
                val owner = info.user().getOrNull()
                if (owner != null && owner != own) continue
                val start = info.startInstant().getOrNull()
                if (start == null) {
                    // A process that ended since the listing shows nothing either.
                    if (ProcessHandle.of(handle.pid()).isPresent) return null
                    continue
                }
                when (info.command().getOrNull()) {
                    null -> unreadable += ProcessId(handle.pid(), start)
                    command -> matching += ProcessId(handle.pid(), start)
                }
            }
        }
        return Inventory(matching, unreadable)
    }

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
