package app.renkan.library.index

import app.renkan.library.index.EntryRole.Metadata
import app.renkan.library.index.EntryRole.Ignored
import app.renkan.library.index.EntryRole.Page
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EntryNamesTest {

    @Test
    fun relativeNamesAreSafe() {
        val safe = listOf(
            "page-1.png", "chapter/page-1.png", "a/./b.png", "..png", "a..b/c.png", "page-13-caf\u00e9.png",
            "page-13-cafe\u0301.png", " spaced .png", "日本/01.png", "C.png", "a/C:/b.png",
        )
        safe.forEach { assertTrue(EntryNames.isSafe(it), it) }
    }

    @Test
    fun traversalAbsoluteDriveAndControlNamesAreUnsafe() {
        val unsafe = listOf(
            "", "../page.png", "a/../../page.png", "a/..", "..", "/page.png", "//server/page.png",
            "\\page.png", "a\\..\\..\\page.png", "c:", "C:page.png", "C:/page.png", "c:\\page.png",
            "page\u0000.png", "page\n.png", "page\u007f.png",
        )
        unsafe.forEach { assertFalse(EntryNames.isSafe(it), it.replace("\u0000", "\\0")) }
    }

    @Test
    fun pngJpegAndWebpNamesArePagesInAnyFolderAndCase() {
        assertEquals(Page, EntryNames.role("page-1.png"))
        assertEquals(Page, EntryNames.role("sub/PAGE-2.PNG"))
        assertEquals(Page, EntryNames.role("page-5.jpg"))
        assertEquals(Page, EntryNames.role("page-5.JPEG"))
        assertEquals(Page, EntryNames.role("page-8.png"))
        assertEquals(Page, EntryNames.role("page-9.webp"))
        assertEquals(Page, EntryNames.role("sub/page-9.WebP"))
    }

    @Test
    fun metadataIsRecognizedOnlyAtTheRoot() {
        assertEquals(Metadata, EntryNames.role("ComicInfo.xml"))
        assertEquals(Metadata, EntryNames.role("comicinfo.XML"))
        assertEquals(Ignored, EntryNames.role("extras/ComicInfo.xml"))
    }

    @Test
    fun otherFilesFoldersAndMacMetadataAreIgnored() {
        val ignored = listOf(
            "notes.txt", "page.gif", "page.avif", "png", "page.png/", "__MACOSX/page-1.png", "__MACOSX/._page-1.png",
            "._page-1.png", "sub/._page-1.png", "page.png.txt",
        )
        ignored.forEach { assertEquals(Ignored, EntryNames.role(it), it) }
    }
}
