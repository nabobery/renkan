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
     * Runs `scenario:Shape:chapters` in a JVM whose heap is [args] `1` MiB, at `2` MiB, with `3` MiB of
     * allowance for a measured merge, which the default stands in for when it is left out.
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
        val scratch = Files.createTempDirectory("renkan-capacity").also { it.toFile().deleteOnExit() }
        try {
            val available = productionAvailableBytes(heapMiB)
            val documents = PathDocuments()
            val localChapters = LocalChapterFolder { folder -> PathDocuments.describe(folder) }
            fun config(of: Scenario) = CapacityConfig(
                scenario = of,
                shape = shape,
                chapters = chapters,
                seed = SEED,
                run = run,
                heapClassMiB = heapMiB,
                productionAvailableBytes = available,
                mergeAllowanceBytes = allowanceMiB * MIB_BYTES,
                databasePath = scratch.resolve("library.db"),
                workDir = scratch.resolve("work"),
                capChapters = if (of == Scenario.OverCap) chapters - 1 else null,
            )
            // A cold open measures a library that a restore of the same run made.
            val result = runBlocking {
                if (scenario == Scenario.Cold) {
                    runCapacity(config(Scenario.Restore), DesktopProbe(), documents, localChapters)
                    runCapacity(config(Scenario.Cold), DesktopProbe(), documents, localChapters)
                } else {
                    runCapacity(config(scenario), DesktopProbe(), documents, localChapters)
                }
            }
            println(PREFIX + result.toJsonLine())
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    /** The scenarios that a run without arguments measures, in order. */
    val ALL = buildList {
        for (chapters in listOf(1_000, 20_000, 200_000)) {
            for (entry in listOf(
                "restore:Uniform", "restore:Skew", "restore:LargestTitle", "restore:WideText",
                "merge:Uniform", "mergeMeasured:Uniform", "mergeMeasured:Skew", "rollback:Uniform", "cold:Uniform",
            )) {
                add("$entry:$chapters")
            }
        }
        add("noCapacity:Uniform:1000")
        add("overCap:Uniform:${CAPACITY_CHAPTER_CAP + 1}")
    }

    /** Where the lines go when nothing else is asked for, from the shared module's own directory. */
    fun defaultOutput(projectDir: Path): Path = projectDir.resolve("build").resolve("capacity").resolve("desktop")
}
