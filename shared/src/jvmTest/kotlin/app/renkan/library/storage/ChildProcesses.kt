package app.renkan.library.storage

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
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
    val child = startChild(mainClass, Path(path).parent, "child-$scenario", listOf(scenario, path), jvmOptions)
    return child.process.endingAfter {
        val lines = child.awaitReady()
        check(child.process.isAlive) { "The child exited before it was killed. ${child.errors.readText()}" }

        child.process.destroyForcibly()

        check(child.process.waitFor(2, MINUTES)) { "The child survived being killed." }
        assertNotEquals(0, child.process.exitValue())
        lines
    }
}

/**
 * Runs [mainClass] as [killChildWhenReady] does, but once it is ready ends its standard input instead of killing it.
 * Killing a child ends its input too, and the end can reach the child before the kill does. Returns its exit code.
 */
fun endInputWhenReady(mainClass: Class<*>, scenario: String, path: String): Int {
    val child = startChild(mainClass, Path(path).parent, "child-$scenario", listOf(scenario, path), emptyArray())
    return child.process.endingAfter {
        child.awaitReady()
        child.process.outputStream.close()
        check(child.process.waitFor(2, MINUTES)) { "The child kept running after its input ended. ${child.errors.readText()}" }
        child.process.exitValue()
    }
}

/** How long [killChildWhenReady] waits for the child to say it is ready. */
private const val READY_WITHIN_MINUTES = 2L

/** What a child exits with when its standard input ends while it waits in [awaitKill]. */
const val INPUT_ENDED = 3

private class Child(val process: Process, val errors: File) {
    private val readyBy = System.nanoTime() + MINUTES.toNanos(READY_WITHIN_MINUTES)

    private fun untilReadyBy() = (readyBy - System.nanoTime()).coerceAtLeast(0)

    /** Waits until the child prints [READY_TO_BE_KILLED], and returns the lines printed before. */
    fun awaitReady(): List<String> {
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
        return lines
    }
}

/** Starts [mainClass] with this test's class path and [arguments], with its argument file and error output in [directory] under [name]. */
private fun startChild(mainClass: Class<*>, directory: java.nio.file.Path, name: String, arguments: List<String>, jvmOptions: Array<out String>): Child {
    val argumentFile = directory.resolve("$name.args")
    argumentFile.writeText(
        (listOf("-cp", System.getProperty("java.class.path"), "-Djava.io.tmpdir=$directory") + jvmOptions)
            .joinToString("\n", transform = ::argumentFileEntry),
    )
    val java = Path(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
    val errors = directory.resolve("$name.err").toFile()
    val process = ProcessBuilder(listOf(java.toString(), "@$argumentFile", mainClass.name) + arguments)
        .redirectError(errors)
        .start()
    return Child(process, errors)
}

/**
 * Runs [block], then kills this process and waits at most two minutes for it to end, failing when it does not or the
 * wait is interrupted. Such a failure is added to the one [block] threw rather than replacing it.
 */
private inline fun <T> Process.endingAfter(block: () -> T): T {
    var failure: Throwable? = null
    try {
        return block()
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        val ending = try {
            destroyForcibly()
            CompletableFuture.supplyAsync { waitFor() }.get(2, MINUTES)
            null
        } catch (_: TimeoutException) {
            IllegalStateException("The child survived being killed.")
        } catch (failed: ExecutionException) {
            failed.cause ?: failed
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            interrupted
        }
        if (ending != null) {
            if (failure == null) throw ending else failure.addSuppressed(ending)
        }
    }
}

/**
 * Waits until the test kills this process. Killing it also ends its standard input, and the end can arrive first.
 * The process then halts with [INPUT_ENDED] at once, leaving its files as a kill would, instead of unwinding.
 */
fun awaitKill(): Nothing {
    System.`in`.read()
    System.err.println("Standard input ended before the test killed this process.")
    Runtime.getRuntime().halt(INPUT_ENDED)
    error("Halting returned.")
}

/** Quotes one argument for a Java argument file, where a backslash escapes the next character. */
private fun argumentFileEntry(argument: String): String =
    "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/**
 * Runs [mainClass] with this test's class path in a separate JVM until it exits, passing [arguments] after the class.
 * Returns the lines it printed, and fails with what it reported when it exits with an error.
 */
fun runChild(mainClass: Class<*>, directory: java.nio.file.Path, arguments: List<String>, vararg jvmOptions: String): List<String> {
    val child = startChild(mainClass, directory, "child-${mainClass.simpleName}", arguments, jvmOptions)
    return child.process.endingAfter {
        val lines = CompletableFuture.supplyAsync { child.process.inputStream.bufferedReader().readLines() }.get(5, MINUTES)
        check(child.process.waitFor(1, MINUTES)) { "The child did not exit." }
        check(child.process.exitValue() == 0) { "The child failed. ${child.errors.readText()}" }
        lines
    }
}
