package app.renkan.library.storage

import java.io.File
import java.nio.file.Files

actual fun createTemporaryDirectory(): String = Files.createTempDirectory("renkan-library").toString()

actual fun deleteRecursively(path: String) {
    check(File(path).deleteRecursively()) { "Could not delete $path" }
}
