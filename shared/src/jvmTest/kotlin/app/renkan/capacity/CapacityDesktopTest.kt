package app.renkan.capacity

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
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
        val allowance = System.getProperty("renkan.capacityMergeAllowanceMiB")?.trim()?.toLong()
            ?: DEFAULT_MERGE_ALLOWANCE_BYTES / MIB_BYTES
        val project = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        val out = System.getProperty("renkan.capacityOut")?.let { Path.of(it).toAbsolutePath() }
            ?: CapacityDesktopChild.defaultOutput(project)
        Files.createDirectories(out)
        val entries = asked.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val results = out.resolve("results.jsonl")
        val failures = ArrayList<String>()
        var measured = 0
        // What an earlier run that was killed left behind is removed before this one starts.
        removeEarlierRuns()
        for (heap in heaps) for (entry in entries) for (run in 1..runs) {
            val line = if (entry.startsWith("cold:")) coldLine(entry, run, heap, allowance, failures)
                else resultLine(entry, run, heap, allowance, failures)
            if (line == null) continue
            measured++
            Files.writeString(results, line + "\n", Charsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
            println(line)
        }
        assertTrue(measured > 0, "no capacity run happened")
        assertTrue(results.toFile().length() > 0, "no result was kept")
        assertEquals(emptyList(), failures)
    }

    /** Runs [entry] once, returns its line, and names what went wrong with it in [failures]. */
    private fun resultLine(
        entry: String,
        run: Int,
        heap: Long,
        allowance: Long,
        failures: MutableList<String>,
        extra: List<String> = emptyList(),
    ): String? {
        val (exit, printed) = run(entry, run, heap, allowance, extra)
        if (printed == null || exit != 0) {
            failures += "$entry run $run at $heap MiB exited with $exit and printed no result"
            return null
        }
        if (!printed.contains("\"passed\":true")) failures += "$entry run $run at $heap MiB did not pass: $printed"
        return printed
    }

    /**
     * Opens the library that a restore of this run keeps, in a process of its own, and keeps the cold open's
     * line. The restore's line is a precondition only: a cold run whose library was not restored has failed.
     */
    private fun coldLine(entry: String, run: Int, heap: Long, allowance: Long, failures: MutableList<String>): String? {
        val setup = "restore:${entry.substringAfter(':')}"
        try {
            val (exit, printed) = run(setup, run, heap, allowance, extra = listOf("true"))
            if (printed == null || exit != 0 || !printed.contains("\"passed\":true")) {
                failures += "$entry run $run at $heap MiB: its setup restore failed: ${printed ?: "exit $exit"}"
                return null
            }
            return resultLine(
                entry, run, heap, allowance, failures,
                extra = listOf("false", CapacityDesktopChild.keptDatabase().toString()),
            )
        } finally {
            // The kept library goes with the pair, whether the cold open ran or not.
            CapacityDesktopChild.keptDirectory().toFile().deleteRecursively()
        }
    }

    /** Removes the scratch folders and kept libraries that a run which was killed left behind. */
    private fun removeEarlierRuns() {
        val temporary = Path.of(System.getProperty("java.io.tmpdir")).toFile()
        for (left in temporary.listFiles().orEmpty()) {
            if (left.name.startsWith(CapacityDesktopChild.SCRATCH_PREFIX)) left.deleteRecursively()
        }
    }

    /** Starts [entry] in a JVM with [heap] MiB of heap, and returns its exit code and its result line. */
    private fun run(entry: String, run: Int, heap: Long, allowance: Long, extra: List<String> = emptyList()): Pair<Int, String?> {
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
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
                allowance.toString(),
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
            return -1 to null
        }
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
    }
}
