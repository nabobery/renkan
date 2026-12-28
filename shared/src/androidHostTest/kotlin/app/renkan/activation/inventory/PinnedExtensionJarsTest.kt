package app.renkan.activation.inventory

import java.nio.file.Files
import java.nio.file.Path
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class PinnedExtensionJarsTest {
    @Test
    fun everyExternalReferenceHasOneClassificationAndNoExtensionClassLoads() {
        val path = System.getProperty("renkan.extensionJars")
        if (path == null) {
            println("Extension inventory skipped: no JAR directory supplied")
            return
        }
        val directory = Path.of(path)
        if (!Files.isDirectory(directory)) fail("renkan.extensionJars points to a missing directory")
        val jars = verifiedJars(directory)
        assertEquals(11, jars.size)
        val output = Files.createDirectories(Path.of("build/reports/extension-inventory"))
        val names = mutableSetOf<String>()
        val results = Recording().use { recording ->
            recording.enable("jdk.ClassLoad").withoutStackTrace()
            recording.start()
            val results = jars.mapValues { (_, bytes) ->
                inventory(bytes, names).also { assertTrue(it.isNotEmpty()) }
            }
            recording.stop()
            val events = Files.createTempFile(output, "loads", ".jfr")
            try {
                recording.dump(events)
                val loads = RecordingFile.readAllEvents(events).filter { it.eventType.name == "jdk.ClassLoad" }
                assertTrue(loads.isNotEmpty())
                assertTrue(loads.none { it.getClass("loadedClass").name.replace('.', '/') in names })
            } finally {
                Files.deleteIfExists(events)
            }
            results
        }
        assertTrue(names.isNotEmpty())
        writeReport(output.resolve("references.tsv"), results)
    }
}
