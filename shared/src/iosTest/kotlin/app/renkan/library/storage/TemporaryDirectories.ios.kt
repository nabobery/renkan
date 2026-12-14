package app.renkan.library.storage

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

@OptIn(ExperimentalForeignApi::class)
actual fun createTemporaryDirectory(): String {
    val path = NSTemporaryDirectory().trimEnd('/') + "/renkan-library-" + NSUUID().UUIDString
    check(NSFileManager.defaultManager.createDirectoryAtPath(path, false, null, null)) { "Could not create $path" }
    return path
}

@OptIn(ExperimentalForeignApi::class)
actual fun deleteRecursively(path: String) {
    check(NSFileManager.defaultManager.removeItemAtPath(path, null)) { "Could not delete $path" }
}
