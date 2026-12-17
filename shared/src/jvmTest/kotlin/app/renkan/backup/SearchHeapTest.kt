package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.storage.libraryTest
import app.renkan.reader.ResourceBudget
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SearchHeapTest {
    @Test
    fun controllerReleasesTheBudgetOnSuccessAndRefusalUnderAHardHeapLimit() = libraryTest { path ->
        val directory = Path.of(path).parent
        val arguments = directory.resolve("heap.args")
        val options = listOf("-Xmx64m", "-cp", System.getProperty("java.class.path"))
        Files.writeString(arguments, options.joinToString("\n") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" })
        val java = Path.of(System.getProperty("java.home"), "bin", if (File.separatorChar == '\\') "java.exe" else "java")
        val log = directory.resolve("child.log").toFile()
        val child = ProcessBuilder(java.toString(), "@$arguments", SearchHeapChild::class.java.name, directory.toString())
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            check(child.waitFor(2, TimeUnit.MINUTES)) { "The constrained preview did not finish." }
            assertEquals(0, child.exitValue(), log.readText())
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor()
        }
    }
}

object SearchHeapChild {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val directory = Path.of(args.single())
        val file = directory.resolve("generated.gz")
        val limits = PreviewLimits.within(64L * 1024 * 1024)
        val memory = ResourceBudget(limits.reservedBytes)
        val staging = directory.resolve("copies")
        val controller = BackupController(
            { PickedPath(file) }, ArchiveStaging(staging, limits.backup.maxCompressedBytes),
            MutableStateFlow(LibraryState(loaded = true)), memory, limits.reservedBytes, this, previewDecode(limits.backup), limits.backup,
        )
        val node = """{"name":"","_type":"HEADER","_cmaps":{"name":"java.lang.String"}}"""
        val simple = "[$node]"
        val wide = simple.dropLast(1).padEnd(16383) + "]"
        for ((count, document) in listOf(5000 to simple, 512 to wide, 10000 to simple)) {
            GZIPOutputStream(Files.newOutputStream(file)).use { stream ->
                repeat(count) { index -> stream.write(proto { generatedSearch(index.toLong(), filters = document) }) }
            }
            withTimeout(60_000) {
                controller.choose()
                val state = controller.state.first { it !is BackupState.Working }
                if (count == 10000) {
                    check(state == BackupState.Idle(PreviewProblem.TooLarge))
                } else {
                    check(state is BackupState.Shown && memory.inUse == limits.reservedBytes)
                    controller.select(state.result, PreviewGroup.SavedSearches, true)
                    controller.state.first { shown ->
                        shown is BackupState.Shown && shown.preview.groups.any { it.group == PreviewGroup.SavedSearches && it.count.included == count }
                    }
                }
                controller.current().end()
                check(memory.inUse == 0L && Files.list(staging).use { it.findAny().isEmpty })
            }
        }
        controller.end()
    }
}
