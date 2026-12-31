package app.renkan.library.storage

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.MINUTES
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeoutException
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.test.assertNotEquals

/** What a child process prints once it reached the point where the test kills it. */
const val READY_TO_BE_KILLED = "ready-to-be-killed"

/**
 * Runs [mainClass] with this test's class path in a separate JVM, passing [scenario] and the
 * library [path], and kills it once it prints [READY_TO_BE_KILLED]. Returns the lines printed before.
 */
fun killChildWhenReady(mainClass: Class<*>, scenario: String, path: String, vararg jvmOptions: String): List<String> {
    val directory = Path(path).parent
    val argumentFile = directory.resolve("child-$scenario.args")
    argumentFile.writeText(
        (listOf("-cp", System.getProperty("java.class.path"), "-Djava.io.tmpdir=$directory") + jvmOptions)
            .joinToString("\n", transform = ::argumentFileEntry),
    )
    val java = Path(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
    val errors = directory.resolve("child-$scenario.err").toFile()
    val process = ProcessBuilder(java.toString(), "@$argumentFile", mainClass.name, scenario, path)
        .redirectError(errors)
        .start()
    val readyBy = System.nanoTime() + MINUTES.toNanos(READY_WITHIN_MINUTES)
    fun untilReadyBy() = (readyBy - System.nanoTime()).coerceAtLeast(0)
    var failure: Throwable? = null
    try {
        val output = process.inputStream.bufferedReader()
        // Null when the output ends first. A child that is exiting can still look alive then.
        val reading = CompletableFuture.supplyAsync {
            val before = mutableListOf<String>()
            var line = output.readLine()
            while (line != null && line != READY_TO_BE_KILLED) {
                before += line
                line = output.readLine()
            }
            before.takeIf { line != null }
        }
        val lines = try {
            reading.get(untilReadyBy(), NANOSECONDS)
        } catch (_: TimeoutException) {
            error("The child was not ready within $READY_WITHIN_MINUTES minutes. ${errors.readText()}")
        }
        if (lines == null) {
            check(process.waitFor(untilReadyBy(), NANOSECONDS)) {
                "The child closed its output without being ready and was still running after $READY_WITHIN_MINUTES minutes. ${errors.readText()}"
            }
            error("The child exited with ${process.exitValue()} before it was ready. ${errors.readText()}")
        }
        check(process.isAlive) { "The child exited before it was killed. ${errors.readText()}" }

        process.destroyForcibly()

        check(process.waitFor(2, MINUTES)) { "The child survived being killed." }
        assertNotEquals(0, process.exitValue())
        return lines
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        if (!process.destroyForcibly().waitFor(2, MINUTES)) {
            val survived = IllegalStateException("The child survived being killed.")
            if (failure == null) throw survived else failure.addSuppressed(survived)
        }
    }
}

/** How long [killChildWhenReady] waits for the child to say it is ready. */
private const val READY_WITHIN_MINUTES = 2L

/** Waits until the test kills this process. */
fun awaitKill(): Nothing {
    System.`in`.read()
    error("Standard input closed before the test killed this process.")
}

/** Quotes one argument for a Java argument file, where a backslash escapes the next character. */
private fun argumentFileEntry(argument: String): String =
    "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/**
 * Runs [mainClass] with this test's class path in a separate JVM until it exits, passing [arguments] after the class.
 * Returns the lines it printed, and fails with what it reported when it exits with an error.
 */
fun runChild(mainClass: Class<*>, directory: java.nio.file.Path, arguments: List<String>, vararg jvmOptions: String): List<String> {
    val argumentFile = directory.resolve("child-${mainClass.simpleName}.args")
    argumentFile.writeText(
        (listOf("-cp", System.getProperty("java.class.path"), "-Djava.io.tmpdir=$directory") + jvmOptions)
            .joinToString("\n", transform = ::argumentFileEntry),
    )
    val java = Path(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
    val errors = directory.resolve("child-${mainClass.simpleName}.err").toFile()
    val process = ProcessBuilder(listOf(java.toString(), "@$argumentFile", mainClass.name) + arguments)
        .redirectError(errors)
        .start()
    try {
        val lines = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().readLines() }.get(5, MINUTES)
        check(process.waitFor(1, MINUTES)) { "The child did not exit." }
        check(process.exitValue() == 0) { "The child failed. ${errors.readText()}" }
        return lines
    } finally {
        process.destroyForcibly().waitFor()
    }
}
