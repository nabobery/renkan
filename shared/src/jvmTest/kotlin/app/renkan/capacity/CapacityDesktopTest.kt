package app.renkan.capacity

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit.SECONDS
import java.util.concurrent.TimeUnit.MINUTES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the capacity scenarios the build was asked for, each in a JVM of its own, and keeps what they measured.
 * It does nothing unless `renkan.capacity` names the scenarios, so that an ordinary test run measures nothing.
 */
class CapacityDesktopTest {

    @Test
    fun measuresTheScenariosThatWereAskedFor() {
        val asked = System.getProperty("renkan.capacity") ?: return
        val runs = System.getProperty("renkan.capacityRuns")?.trim()?.toInt() ?: DEFAULT_RUNS
        val heaps = (System.getProperty("renkan.capacityHeaps") ?: DEFAULT_HEAPS).split(',').map { it.trim().toLong() }
        val project = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        val out = System.getProperty("renkan.capacityOut")?.let { Path.of(it).toAbsolutePath() }
            ?: CapacityDesktopChild.defaultOutput(project)
        Files.createDirectories(out)
        val entries = asked.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val results = out.resolve("results.jsonl")
        val failures = ArrayList<String>()
        var measured = 0
        DesktopRunLock.acquire().use {
            // What an earlier run that was killed left behind is removed before this one starts.
            removeEarlierRuns()
            for (heap in heaps) for (entry in entries) for (run in 1..runs) {
                // Every attempt is kept: one that left no line of its own is recorded as the failure it was, in the
                // shape the emulator script writes, so that no run is missing from the group it belongs to.
                val line = if (entry.startsWith("cold:")) coldLine(entry, run, heap, failures)
                    else resultLine(entry, run, heap, failures)
                measured++
                Files.writeString(results, stamped(line) + "\n", Charsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
                println(line)
            }
            assertTrue(measured > 0, "no capacity run happened")
            assertTrue(results.toFile().length() > 0, "no result was kept")
            assertEquals(emptyList(), failures)
        }
    }

    @Test
    fun syntheticFailuresPreserveTheRequestedMeasurementMode() {
        val profiling = System.getenv("RENKAN_CAPACITY_SQLITE") == "true"
        val failed = syntheticLine("restore:Uniform:1000", 1, 512, OUTCOME_PROCESS_ENDED, false, "no result")
        val setup = syntheticLine("cold:Uniform:1000", 1, 512, OUTCOME_SETUP_FAILED, false, "no setup")
        for (line in listOf(failed, setup)) {
            assertEquals(profiling, "\"sqliteProfile\":{}" in line)
        }
    }

    /** Runs [entry] once, returns the line to keep, and names what went wrong with it in [failures]. */
    private fun resultLine(
        entry: String,
        run: Int,
        heap: Long,
        failures: MutableList<String>,
        extra: List<String> = emptyList(),
    ): String {
        val (exit, printed) = run(entry, run, heap, extra)
        if (printed == null) {
            val reason = if (exit == STOPPED) "it was stopped before it printed a result" else "it printed no result"
            failures += "$entry run $run at $heap MiB: $reason"
            return syntheticLine(entry, run, heap, OUTCOME_PROCESS_ENDED, passed = false, reason)
        }
        // A process that ended badly after printing has not finished its run, whatever the line says.
        if (exit != 0) {
            val reason = if (exit == STOPPED) "it was stopped after it printed a result" else "it exited with $exit"
            failures += "$entry run $run at $heap MiB: $reason"
            return syntheticLine(entry, run, heap, OUTCOME_PROCESS_ENDED, passed = false, reason)
        }
        if (!printed.contains("\"passed\":true")) failures += "$entry run $run at $heap MiB did not pass: $printed"
        return printed
    }

    /**
     * Opens the library that a restore of this run keeps, in a process of its own, and keeps the cold open's
     * line. The restore's line is a precondition only: a cold run whose library was not restored has failed.
     * Where that restore was refused by the preview limits, there is no library to open, so the pair is
     * recorded as that same expected refusal and no cold process is started.
     */
    private fun coldLine(entry: String, run: Int, heap: Long, failures: MutableList<String>): String {
        val setup = "restore:${entry.substringAfter(':')}"
        fun failed(reason: String): String {
            failures += "$entry run $run at $heap MiB: $reason"
            return syntheticLine(entry, run, heap, OUTCOME_SETUP_FAILED, passed = false, reason)
        }
        try {
            val (exit, printed) = run(setup, run, heap, extra = listOf("true"))
            if (printed == null) {
                return failed(
                    if (exit == STOPPED) "its setup restore was stopped before it printed a result"
                    else "its setup restore printed no result",
                )
            }
            if (exit != 0) return failed("its setup restore exited with $exit")
            if (!printed.contains("\"passed\":true")) return failed("its setup restore did not pass")
            val outcome = outcomeOf(printed)
            if (outcome == CapacityResult.OUTCOME_REFUSED_BY_PREVIEW_LIMITS) return refusedLine(entry, run, heap)
            if (outcome != CapacityResult.OUTCOME_IMPORTED) return failed("its setup restore ended as $outcome")
            return resultLine(
                entry, run, heap, failures,
                extra = listOf("false", CapacityDesktopChild.keptDatabase().toString()),
            )
        } finally {
            // The kept library goes with the pair, whether the cold open ran or not.
            CapacityDesktopChild.keptDirectory().toFile().deleteRecursively()
        }
    }

    /** The outcome that a child's line names, which tells the refusal it expected from one it did not. */
    private fun outcomeOf(line: String): String? =
        Regex("\"outcome\":\"([^\"]*)\"").find(line)?.groupValues?.get(1)

    /**
     * The line of a cold run whose setup restore the preview limits refused, which is what a small class does
     * and what the cold run of that class expects.
     */
    private fun refusedLine(entry: String, run: Int, heap: Long): String =
        syntheticLine(entry, run, heap, CapacityResult.OUTCOME_REFUSED_BY_PREVIEW_LIMITS, passed = true, SETUP_REFUSAL_REASON)

    /**
     * One line for an attempt that a child left none for, in the shape the emulator script writes: the identity
     * the entry asked for, the outcome, and why it came to that.
     */
    private fun syntheticLine(entry: String, run: Int, heap: Long, outcome: String, passed: Boolean, reason: String): String {
        val parts = entry.split(':')
        val fields = mutableListOf(
            "\"platform\":${text(CapacityResult.PLATFORM_DESKTOP)}",
            "\"heapClassMiB\":$heap",
            "\"maxMemory\":0",
            "\"productionAvailableBytes\":0",
            "\"availableBytes\":0",
            "\"previewShareBytes\":0",
            "\"mergeShareBytes\":0",
            "\"mergeReservedPeakBytes\":0",
            "\"admitted\":false",
            "\"ballastBytes\":0",
            "\"memoryClassMiB\":null",
            "\"largeMemoryClassMiB\":null",
            "\"scenario\":${text(parts[0].lowercase())}",
            "\"shape\":${text(parts[1].lowercase())}",
            "\"chapters\":${parts[2].toInt()}",
            "\"seed\":0",
            "\"run\":$run",
            "\"outcome\":${text(outcome)}",
            "\"passed\":$passed",
            "\"reason\":${text(reason)}",
            "\"timings\":{}",
            "\"memory\":{}",
            "\"disk\":{}",
            "\"freeBytesDb\":0",
            "\"freeBytesStaging\":0",
            "\"diskGate\":{\"freeBytes\":0,\"neededBytes\":0,\"passed\":false}",
            "\"restoreUsage\":[]",
            "\"mergeUsage\":[]",
            "\"expected\":{}",
            "\"found\":{}",
            "\"checks\":{}",
        )
        if (CapacityDesktopChild.sqliteProfiling) fields += "\"sqliteProfile\":{}"
        return fields.joinToString(",", prefix = "{", postfix = "}")
    }

    /** [value] as the text of a JSON string. */
    private fun text(value: String): String = buildString {
        append('"')
        for (letter in value) when {
            letter == '"' -> append("\\\"")
            letter == '\\' -> append("\\\\")
            letter < ' ' -> append("\\u").append(letter.code.toString(16).padStart(4, '0'))
            else -> append(letter)
        }
        append('"')
    }

    /** Removes the scratch folders and kept libraries that a run which was killed left behind. */
    private fun removeEarlierRuns() {
        val temporary = Path.of(System.getProperty("java.io.tmpdir")).toFile()
        for (left in temporary.listFiles().orEmpty()) {
            if (left.name.startsWith(CapacityDesktopChild.SCRATCH_PREFIX)) left.deleteRecursively()
        }
    }

    /** When the last child started and ended, by the host's clock in UTC. */
    private var startedAt: Instant? = null
    private var endedAt: Instant? = null

    /** [line] with the host times of the child that made it, so that a run can be set beside what else ran. */
    private fun stamped(line: String): String {
        val times = ",\"hostStartedAt\":\"${startedAt?.truncatedTo(SECONDS) ?: ""}\",\"hostEndedAt\":\"${endedAt?.truncatedTo(SECONDS) ?: ""}\""
        return line.trimEnd().removeSuffix("}") + times + "}"
    }

    /** Starts [entry] in a JVM with [heap] MiB of heap, and returns its exit code and its result line. */
    private fun run(entry: String, run: Int, heap: Long, extra: List<String> = emptyList()): Pair<Int, String?> {
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        startedAt = Instant.now()
        val process = ProcessBuilder(
            listOf(
                java.toString(),
                "-Xmx${heap}m",
                "-cp",
                System.getProperty("java.class.path"),
                CapacityDesktopChild::class.java.name,
                entry,
                run.toString(),
                heap.toString(),
            ) + extra,
        ).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().use { stream -> output.append(stream.readText()) }
        }.also {
            it.isDaemon = true
            it.start()
        }
        if (!process.waitFor(LIMIT_MINUTES, MINUTES)) {
            process.destroyForcibly()
            endedAt = Instant.now()
            return STOPPED to null
        }
        endedAt = Instant.now()
        reader.join(1_000)
        val line = output.lineSequence().firstOrNull { it.startsWith(CapacityDesktopChild.PREFIX) }
            ?.removePrefix(CapacityDesktopChild.PREFIX)
        if (line == null) println(output)
        return process.exitValue() to line
    }

    private companion object {
        const val DEFAULT_RUNS = 5
        const val DEFAULT_HEAPS = "512,1024,2048"

        /** Past the longest limit a run may take, so that a child that hangs is killed rather than waited on. */
        const val LIMIT_MINUTES = 13L

        /** What a child that had to be killed returns, which no exit of its own can. */
        const val STOPPED = -1

        const val OUTCOME_PROCESS_ENDED = "processEnded"
        const val OUTCOME_SETUP_FAILED = "setupFailed"

        /** What a cold run's setup restore was refused with, which the cold run of that class expects too. */
        const val SETUP_REFUSAL_REASON = "its setup restore was refused by the preview limits, as expected"
    }
}

internal object DesktopRunLock {
    val path: Path get() = Path.of(System.getProperty("java.io.tmpdir"), "renkan-capacity.lock")

    /**
     * Refuses a second runner in this process before it opens the file. Closing any channel on the file drops this
     * process's operating-system lock, so a refused attempt must never open one.
     */
    private val heldHere = java.util.concurrent.atomic.AtomicBoolean()

    fun acquire(): AutoCloseable {
        val path = path
        check(heldHere.compareAndSet(false, true)) { "Another desktop capacity runner holds $path" }
        try {
            val channel = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)
            try {
                val lock = checkNotNull(channel.tryLock()) { "Another desktop capacity runner holds $path" }
                return AutoCloseable {
                    try { lock.release() } finally { try { channel.close() } finally { heldHere.set(false) } }
                }
            } catch (failure: Throwable) {
                channel.close()
                throw failure
            }
        } catch (failure: Throwable) {
            heldHere.set(false)
            throw failure
        }
    }
}
