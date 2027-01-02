package app.renkan.library.storage

import java.nio.file.Files
import java.nio.file.Path

/**
 * Writes the frozen version 23 library of [LibraryMigrationTest] to the new file named by the only argument, so that
 * the Windows workflow can give an installed Renkan a populated library to upgrade. Refuses a file that exists.
 */
fun main(args: Array<String>) {
    val path = Path.of(args.single()).toAbsolutePath()
    require(Files.notExists(path)) { "$path already exists." }
    Files.createDirectories(path.parent)
    rawExecute(path.toString(), *LibraryMigrationTest().version23.toTypedArray())
}
