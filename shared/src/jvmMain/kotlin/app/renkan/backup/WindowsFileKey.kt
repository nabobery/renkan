package app.renkan.backup

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileSystems
import java.nio.file.Path

private const val FILE_READ_ATTRIBUTES = 0x80
private const val SHARE_READ_WRITE_DELETE = 7
private const val OPEN_EXISTING = 3
private const val FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
private const val FILE_BASIC_INFO = 0
private const val FILE_ID_INFO = 18
private const val FILE_ATTRIBUTE_DIRECTORY = 0x10
private const val FILE_ATTRIBUTE_DEVICE = 0x40
private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
private const val VOLUME_BYTES = 8
private const val ID_BYTES = 16
private const val BASIC_INFO_BYTES = 40
private const val ATTRIBUTES_OFFSET = 32

private interface WindowsFiles : StdCallLibrary {
    fun CreateFileW(path: WString, access: Int, share: Int, security: Pointer?, creation: Int, flags: Int, template: Pointer?): Pointer?
    fun GetFileInformationByHandleEx(file: Pointer, type: Int, info: ByteArray, size: Int): Boolean
    fun CloseHandle(file: Pointer): Boolean
}

private val kernel by lazy { Native.load("kernel32", WindowsFiles::class.java) }

internal fun windowsFileKey(path: Path): String? {
    if (path.fileSystem != FileSystems.getDefault() || !System.getProperty("os.name").startsWith("Windows")) return null
    return try {
        fileIdInfo(path)
    } catch (_: LinkageError) {
        null
    }
}

internal fun windowsNativePath(absolute: String): String = when {
    absolute.length < 248 || absolute.startsWith("\\\\?\\") -> absolute
    absolute.startsWith("\\\\") -> "\\\\?\\UNC\\" + absolute.drop(2)
    else -> "\\\\?\\" + absolute
}

private fun fileIdInfo(path: Path): String? {
    val handle = kernel.CreateFileW(
        WString(windowsNativePath(path.toAbsolutePath().normalize().toString())),
        FILE_READ_ATTRIBUTES,
        SHARE_READ_WRITE_DELETE,
        null,
        OPEN_EXISTING,
        FILE_FLAG_OPEN_REPARSE_POINT,
        null,
    ) ?: return null
    if (Pointer.nativeValue(handle) == -1L) return null
    try {
        val basic = ByteArray(BASIC_INFO_BYTES)
        val id = ByteArray(VOLUME_BYTES + ID_BYTES)
        if (!kernel.GetFileInformationByHandleEx(handle, FILE_BASIC_INFO, basic, basic.size)) return null
        if (!kernel.GetFileInformationByHandleEx(handle, FILE_ID_INFO, id, id.size)) return null
        return windowsIdentity(id, basic)
    } finally {
        kernel.CloseHandle(handle)
    }
}

internal fun windowsIdentity(id: ByteArray, basic: ByteArray): String? {
    val info = ByteBuffer.wrap(basic).order(ByteOrder.LITTLE_ENDIAN)
    val excluded = FILE_ATTRIBUTE_DIRECTORY or FILE_ATTRIBUTE_DEVICE or FILE_ATTRIBUTE_REPARSE_POINT
    if (info.getInt(ATTRIBUTES_OFFSET) and excluded != 0) throw IOException("Not a regular file")
    if ((VOLUME_BYTES until id.size).all { id[it] == 0.toByte() }) return null
    return "win/" + id.toHexString() + "/" + info.getLong(0)
}
