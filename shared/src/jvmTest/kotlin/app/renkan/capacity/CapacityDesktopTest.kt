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
        val entries = if (asked == "all") CapacityDesktopChild.ALL else asked.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val results = out.resolve("results.jsonl")
        val failures = ArrayList<String>()
        var measured = 0
        for (heap in heaps) for (entry in entries) for (run in 1..runs) {
            val (exit, line) = run(entry, run, heap, allowance)
            if (line == null || exit != 0) {
                failures += "$entry run $run at ${heap} MiB exited with $exit and printed no result"
                continue
            }
            measured++
            Files.writeString(results, line + "\n", Charsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
            println(line)
            if (!line.contains("\"passed\":true")) failures += "$entry run $run at $heap MiB did not pass: $line"
        }
        assertTrue(measured > 0, "no capacity run happened")
        assertTrue(results.toFile().length() > 0, "no result was kept")
        assertEquals(emptyList(), failures)
    }

    /** Starts [entry] in a JVM with [heap] MiB of heap, and returns its exit code and its result line. */
    private fun run(entry: String, run: Int, heap: Long, allowance: Long): Pair<Int, String?> {
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        val process = ProcessBuilder(
            java.toString(),
            "-Xmx${heap}m",
            "-cp",
            System.getProperty("java.class.path"),
            CapacityDesktopChild::class.java.name,
            entry,
            run.toString(),
            heap.toString(),
            allowance.toString(),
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
