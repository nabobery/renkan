package app.renkan.capacity

import app.renkan.library.access.PathDocuments
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

/**
 * Runs one capacity scenario in a JVM of its own, so that the heap it measures is fresh, and prints what it
 * measured as one line. [CapacityDesktopTest] starts it and keeps the lines.
 */
object CapacityDesktopChild {

    /** What a result line starts with, so that a run's other output does not have to be read. */
    const val PREFIX = "CAPACITY-RESULT "

    /** The same seed for every run, so that two runs differ only in their heap and their repetition. */
    private const val SEED = 20_240_101L

    /**
     * Runs [args] `0`, `scenario:Shape:chapters`, as repetition `1` in a JVM whose heap class is `2` MiB, with
     * `3` MiB of allowance for a measured merge, which the default stands in for when it is left out. With `4`
     * true, the library it makes is kept for a cold open of its own process; `5` is the library such a run reads.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        val parts = args[0].split(':')
        val scenario = Scenario.entries.first { it.name.equals(parts[0], ignoreCase = true) }
        val shape = Shape.entries.first { it.name.equals(parts[1], ignoreCase = true) }
        val chapters = parts[2].toInt()
        val run = args[1].toInt()
        val heapMiB = args[2].toLong()
        val allowanceMiB = args.getOrNull(3)?.toLong() ?: DEFAULT_MERGE_ALLOWANCE_BYTES / MIB_BYTES
        val keep = args.getOrNull(4)?.toBoolean() ?: false
        val scratch = Files.createTempDirectory(SCRATCH_PREFIX).also { it.toFile().deleteOnExit() }
        try {
            val available = productionAvailableBytes(heapMiB)
            val documents = PathDocuments()
            val localChapters = LocalChapterFolder { folder -> PathDocuments.describe(folder) }
            val database = when {
                args.getOrNull(5) != null -> Path.of(checkNotNull(args.getOrNull(5)))
                keep -> keptDatabase()
                else -> scratch.resolve(DATABASE)
            }
            database.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            fun config(of: Scenario) = CapacityConfig(
                scenario = of,
                shape = shape,
                chapters = chapters,
                seed = SEED,
                run = run,
                heapClassMiB = heapMiB,
                productionAvailableBytes = available,
                mergeAllowanceBytes = allowanceMiB * MIB_BYTES,
                databasePath = database,
                workDir = scratch.resolve(WORK),
                capChapters = if (of == Scenario.OverCap) chapters - 1 else null,
            )
            val result = runBlocking { runCapacity(config(scenario), DesktopProbe(), documents, localChapters) }
            println(PREFIX + result.toJsonLine())
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    /** Where a run that a cold open reads keeps its library, which outlives the process that made it. */
    fun keptDatabase(): Path = keptDirectory().resolve(DATABASE)

    /** The folder a kept library lives in, which a later run removes if an earlier one was killed. */
    fun keptDirectory(): Path = Path.of(System.getProperty("java.io.tmpdir"), KEPT_PREFIX)

    /** The prefix of a run's own scratch folder, which a later run removes if an earlier one was killed. */
    const val SCRATCH_PREFIX = "renkan-capacity-"

    private const val KEPT_PREFIX = "renkan-capacity-kept"
    private const val DATABASE = "library.db"
    private const val WORK = "work"

    /** Where the lines go when nothing else is asked for, from the shared module's own directory. */
    fun defaultOutput(projectDir: Path): Path = projectDir.resolve("build").resolve("capacity").resolve("desktop")
}
