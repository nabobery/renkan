package app.renkan.library.index

import app.renkan.library.storage.PageOrientation

internal val EXIF_IDENTIFIER = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)

private const val TIFF_HEADER_BYTES = 8
private const val TIFF_MAGIC = 42
private const val TIFF_SHORT = 3
private const val IFD_ENTRY_BYTES = 12
private const val ORIENTATION_TAG = 0x0112

/** The orientation in EXIF data that starts with a TIFF header, or [PageOrientation.Normal] when it has none or is malformed. */
internal fun exifOrientation(tiff: ByteArray): PageOrientation {
    if (tiff.size < TIFF_HEADER_BYTES) return PageOrientation.Normal
    val littleEndian = when {
        tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte() -> true
        tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte() -> false
        else -> return PageOrientation.Normal
    }
    fun u16(at: Int): Int {
        val first = tiff[at].toInt() and 0xFF
        val second = tiff[at + 1].toInt() and 0xFF
        return if (littleEndian) first or (second shl 8) else (first shl 8) or second
    }
    fun u32(at: Int): Long {
        val first = u16(at).toLong()
        val second = u16(at + 2).toLong()
        return if (littleEndian) first or (second shl 16) else (first shl 16) or second
    }
    if (u16(2) != TIFF_MAGIC) return PageOrientation.Normal
    val directory = u32(4)
    if (directory < TIFF_HEADER_BYTES || directory > tiff.size - 2L) return PageOrientation.Normal
    val start = directory.toInt()
    val entries = u16(start)
    if (start + 2 + IFD_ENTRY_BYTES * entries > tiff.size) return PageOrientation.Normal
    for (index in 0 until entries) {
        val entry = start + 2 + IFD_ENTRY_BYTES * index
        if (u16(entry) == ORIENTATION_TAG) {
            val single = u16(entry + 2) == TIFF_SHORT && u32(entry + 4) == 1L
            return if (single) PageOrientation.ofExif(u16(entry + 8)) else PageOrientation.Normal
        }
    }
    return PageOrientation.Normal
}
