package app.renkan.library.index

import app.renkan.library.index.ContainerProblem.CorruptDirectory
import app.renkan.library.index.ContainerProblem.DirectoryTooLarge
import app.renkan.library.index.ContainerProblem.Encrypted
import app.renkan.library.index.ContainerProblem.EntryTooLarge
import app.renkan.library.index.ContainerProblem.NoPages
import app.renkan.library.index.ContainerProblem.NotAnArchive
import app.renkan.library.index.ContainerProblem.TooManyEntries
import app.renkan.library.index.ContainerProblem.TotalTooLarge
import app.renkan.library.index.ContainerProblem.Truncated
import app.renkan.library.index.ContainerProblem.UnsafeEntryName
import app.renkan.library.index.ContainerProblem.UnsafeLink
import app.renkan.library.index.ContainerProblem.UnsupportedCompression
import app.renkan.library.index.ContainerProblem.UnsupportedNameEncoding
import app.renkan.library.index.ContainerProblem.UnsupportedVariant
import app.renkan.library.index.MixedChapter.NFC
import app.renkan.library.index.MixedChapter.NFD
import app.renkan.library.index.TestImages.png
import app.renkan.library.index.TestZip.DATA_DESCRIPTOR
import app.renkan.library.index.TestZip.DEFLATED
import app.renkan.library.index.TestZip.Descriptor
import app.renkan.library.index.TestZip.ENCRYPTED
import app.renkan.library.index.TestZip.Entry
import app.renkan.library.index.TestZip.Layout
import app.renkan.library.index.TestZip.STORED
import app.renkan.library.index.TestZip.UTF8_NAMES
import app.renkan.library.storage.PageFailure.ChecksumMismatch
import app.renkan.library.storage.PageFailure.DamagedImage
import app.renkan.library.storage.PageFailure.UnreadableData
import app.renkan.library.storage.PageFailure.UnsupportedFormat
import app.renkan.library.storage.PublicationDate
import java.util.zip.ZipEntry
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.zip.Zip64Mode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class ArchiveIndexTest {

    private val august2021 = Instant.fromEpochMilliseconds(1_629_115_200_000)

    private fun index(bytes: ByteArray, limits: ChapterIndexLimits = ChapterIndexLimits()): ChapterIndex {
        val archive = TrackedArchive(bytes)
        try {
            return runBlocking { LocalChapterIndexer(limits).indexArchive(august2021, archive::open) }
        } finally {
            archive.assertClosed()
        }
    }

    private fun problem(bytes: ByteArray, limits: ChapterIndexLimits = ChapterIndexLimits()): ContainerProblem =
        assertFailsWith<ChapterContainerException> { index(bytes, limits) }.problem

    /** The problem that rejects [bytes], or null when they index. */
    private fun problemOrNull(bytes: ByteArray): ContainerProblem? =
        try {
            index(bytes)
            null
        } catch (failure: ChapterContainerException) {
            failure.problem
        }

    private fun readPage(bytes: ByteArray, page: IndexedPage, expectedSha256: String? = page.contentSha256): ByteArray {
        val archive = TrackedArchive(bytes)
        try {
            return runBlocking {
                LocalChapterIndexer().readArchivePage(page.entryName, page.sourceOrdinal, expectedSha256, archive::open)
            }
        } finally {
            archive.assertClosed()
        }
    }

    @Test
    fun webpPagesKeepTheirPlaceWhetherOrNotTheyCanBeShown() {
        val short = TestWebps.lossy.copyOf(TestWebps.lossy.size - 2)
        val animation = TestWebps.riff(TestWebps.vp8x(TestWebps.ANIMATION), TestWebps.chunk("ANIM", ByteArray(6)))
        val index = index(
            TestZip.archive(listOf(Entry("10.webp", TestWebps.lossless), Entry("2.WEBP", TestWebps.lossyWithAlpha), Entry("3.webp", short), Entry("4.webp", animation), Entry("5.png", TestWebps.lossy, DEFLATED))),
        )

        assertEquals(
            listOf("2.WEBP" to null, "3.webp" to DamagedImage, "4.webp" to UnsupportedFormat, "5.png" to null, "10.webp" to null),
            index.pages.map { it.entryName to it.failure },
        )
        for (page in index.pages.filter { it.failure == null }) {
            assertEquals(Triple(ImageFormat.WebP, TestWebps.WIDTH, TestWebps.HEIGHT), Triple(page.format, page.width, page.height), page.entryName)
        }
    }

    @Test
    fun mixedChapterIsIndexedInNaturalOrderKeepingSourcePositionsAndFailures() {
        val index = index(TestZip.archive(MixedChapter.entries()))

        assertEquals(MixedChapter.readingOrder, index.pages.map { it.entryName })
        val sourceNames = MixedChapter.files.map { it.first }
        index.pages.forEach { page ->
            assertEquals(page.entryName, sourceNames[page.sourceOrdinal])
            val bytes = MixedChapter.files[page.sourceOrdinal].second
            assertEquals(sha256(bytes), page.contentSha256, page.entryName)
            assertEquals(bytes.size.toLong(), page.byteCount, page.entryName)
        }
        val failures = index.pages.associate { it.entryName to it.failure }.filterValues { it != null }
        assertEquals(mapOf("page-7.png" to DamagedImage, "page-8.png" to UnsupportedFormat), failures)
        assertEquals(listOf(NFD to 8, NFC to 2), index.pages.takeLast(2).map { it.entryName to it.sourceOrdinal })
        val spread = index.pages.single { it.entryName == "page-4.png" }
        assertEquals(Triple(ImageFormat.Png, 1600, 1200), Triple(spread.format, spread.width, spread.height))
        val jpeg = index.pages.single { it.entryName == "page-5.jpg" }
        assertEquals(Triple(ImageFormat.Jpeg, 1200, 800), Triple(jpeg.format, jpeg.width, jpeg.height))
        assertNull(index.publicationDate)
        assertEquals(august2021, index.fileModifiedAt)
    }

    @Test
    fun deflatedCopyIndexesExactlyLikeTheStoredOne() {
        val stored = index(TestZip.archive(MixedChapter.entries()))
        val deflated = index(TestZip.archive(MixedChapter.entries(DEFLATED)))

        assertEquals(stored, deflated)
    }

    @Test
    fun validNeighbourReopensAfterFailedPages() {
        val entries = MixedChapter.entries().map {
            if (it.name == "page-6.png") Entry(it.name, it.data, crc = it.crc xor 1) else it
        }
        val bytes = TestZip.archive(entries)
        val index = index(bytes)
        val byName = index.pages.associateBy { it.entryName }

        assertEquals(ChecksumMismatch, byName.getValue("page-6.png").failure)
        assertEquals(sha256(MixedChapter.bytesOf("page-6.png")), byName.getValue("page-6.png").contentSha256)
        assertEquals(listOf(6, 7, 8, 9).map { "page-$it.png" }, index.pages.subList(5, 9).map { it.entryName })

        assertContentEquals(MixedChapter.bytesOf("page-9.png"), readPage(bytes, byName.getValue("page-9.png")))
        assertContentEquals(MixedChapter.bytesOf("page-5.jpg"), readPage(bytes, byName.getValue("page-5.jpg")))
        for ((name, failure) in listOf("page-6.png" to ChecksumMismatch, "page-7.png" to DamagedImage, "page-8.png" to UnsupportedFormat)) {
            assertEquals(failure, assertFailsWith<PageReadException> { readPage(bytes, byName.getValue(name)) }.failure, name)
        }
    }

    @Test
    fun duplicateNamesAreSeparatePagesOpenedByTheirOwnPosition() {
        val first = png(10, 10, label = "first")
        val second = png(10, 10, label = "second")
        val bytes = TestZip.archive(listOf(Entry("dup.png", first), Entry("notes.txt", byteArrayOf(1)), Entry("dup.png", second, DEFLATED)))
        val index = index(bytes)

        assertEquals(listOf("dup.png" to 0, "dup.png" to 2), index.pages.map { it.entryName to it.sourceOrdinal })
        assertContentEquals(first, readPage(bytes, index.pages[0]))
        assertContentEquals(second, readPage(bytes, index.pages[1]))
    }

    @Test
    fun reopeningAChangedArchiveIsReported() {
        val original = TestZip.archive(MixedChapter.entries())
        val page = index(original).pages.first { it.entryName == "page-9.png" }
        val replaced = TestZip.archive(MixedChapter.entries().map { if (it.name == "page-9.png") Entry(it.name, png(800, 1200, "other")) else it })
        val reordered = TestZip.archive(MixedChapter.entries().reversed())

        assertFailsWith<ChapterChangedException> { readPage(replaced, page) }
        assertContentEquals(png(800, 1200, "other"), readPage(replaced, page, expectedSha256 = null))
        assertFailsWith<ChapterChangedException> { readPage(reordered, page) }
    }

    @Test
    fun comicInfoDateIsKeptApartFromTheFileTime() {
        val comicInfo = "<ComicInfo><Title>Ch2 CBZ sample</Title><Year>2003</Year><Month>2</Month><Day>5</Day></ComicInfo>"
        val withDate = MixedChapter.entries() + Entry("ComicInfo.xml", comicInfo.encodeToByteArray(), DEFLATED)
        val index = index(TestZip.archive(withDate))

        assertEquals(PublicationDate(2003, 2, 5), index.publicationDate)
        assertEquals(august2021, index.fileModifiedAt)
        assertEquals(MixedChapter.readingOrder, index.pages.map { it.entryName })

        val unusable = listOf(
            "too large" to (ChapterIndexLimits(maxMetadataBytes = 16) to comicInfo.encodeToByteArray()),
            "declares a document type" to (ChapterIndexLimits() to ("<!DOCTYPE ComicInfo>$comicInfo").encodeToByteArray()),
        )
        for ((case, input) in unusable) {
            val (limits, document) = input
            assertNull(index(TestZip.archive(MixedChapter.entries() + Entry("ComicInfo.xml", document)), limits).publicationDate, case)
        }
        val badChecksum = Entry("ComicInfo.xml", comicInfo.encodeToByteArray(), crc = 1)
        assertNull(index(TestZip.archive(MixedChapter.entries() + badChecksum)).publicationDate)
        val twice = listOf(Entry("ComicInfo.xml", comicInfo.encodeToByteArray()), Entry("comicinfo.xml", comicInfo.encodeToByteArray()))
        assertNull(index(TestZip.archive(MixedChapter.entries() + twice)).publicationDate)
    }

    @Test
    fun unsafeOrUnsupportedEntriesRejectTheArchive() {
        val page = png(4, 4)
        val cases = listOf(
            UnsafeEntryName to Entry("../page.png", page),
            UnsafeEntryName to Entry("chapter/../../page.png", page),
            UnsafeEntryName to Entry("/page.png", page),
            UnsafeEntryName to Entry("C:\\page.png", page),
            UnsafeEntryName to Entry("notes\\..\\..\\notes.txt", byteArrayOf(1)),
            UnsafeEntryName to Entry("page\u0000.png", page),
            UnsafeEntryName to Entry("page\n.png", page),
            UnsafeEntryName to Entry("page\u007f.png", page),
            UnsafeLink to Entry("page-2.png", "/etc/passwd".encodeToByteArray(), unixMode = TestZip.SYMBOLIC_LINK),
            UnsafeLink to Entry("link", "../outside".encodeToByteArray(), unixMode = TestZip.SYMBOLIC_LINK),
            Encrypted to Entry("page-2.png", page, flags = TestZip.UTF8_NAMES or TestZip.ENCRYPTED),
            UnsupportedCompression to Entry("page-2.png", page, method = TestZip.BZIP2, compressed = page),
        )
        for ((expected, entry) in cases) {
            assertEquals(expected, problem(TestZip.archive(listOf(Entry("page-1.png", page), entry))), entry.name)
        }
    }

    @Test
    fun archivesWithoutPagesAreRejected() {
        assertEquals(NoPages, problem(TestZip.archive(emptyList())))
        assertEquals(NoPages, problem(TestZip.archive(listOf(Entry("notes.txt", byteArrayOf(1)), Entry("folder/", ByteArray(0))))))
        assertEquals(NoPages, problem(TestZip.archive(listOf(Entry("ComicInfo.xml", "<ComicInfo/>".encodeToByteArray())))))
        assertEquals(NoPages, problem(TestZip.archive(listOf(Entry("__MACOSX/._page-1.png", byteArrayOf(0, 5, 22, 7))))))
    }

    @Test
    fun damagedOrUnusualContainersAreTyped() {
        val valid = TestZip.archive(MixedChapter.entries())
        val entries = MixedChapter.entries()
        val corruptSignature = valid.copyOf().also { bytes ->
            val directory = (bytes.size - 22 downTo 0).first { bytes.int32(it) == 0x02014b50 }
            bytes[directory] = 0
        }
        val cases = listOf(
            "text file" to (NotAnArchive to "not an archive".encodeToByteArray()),
            "empty file" to (NotAnArchive to ByteArray(0)),
            "first half of an archive" to (Truncated to valid.copyOf(valid.size / 2)),
            "end record only partly present" to (Truncated to valid.copyOf(valid.size - 10)),
            "entry count larger than the directory" to (CorruptDirectory to TestZip.archive(entries, Layout(declaredEntries = entries.size + 1))),
            "entry count smaller than the directory" to (CorruptDirectory to TestZip.archive(entries, Layout(declaredEntries = entries.size - 1))),
            "directory size too small" to (CorruptDirectory to TestZip.archive(entries, Layout(directorySizeDelta = -10))),
            "directory size past its end record" to (CorruptDirectory to TestZip.archive(entries, Layout(directorySizeDelta = 10))),
            "damaged directory record" to (CorruptDirectory to corruptSignature),
            "data before the archive" to (UnsupportedVariant to TestZip.archive(entries, Layout(prefix = ByteArray(100)))),
            "bytes between directory and end record" to (CorruptDirectory to TestZip.archive(entries, Layout(gapAfterDirectory = 8))),
            "split archive" to (UnsupportedVariant to TestZip.archive(entries, Layout(diskNumber = 1))),
            "split ZIP64 archive" to (UnsupportedVariant to TestZip.archive(entries, Layout(zip64 = true, diskNumber = 1))),
        )
        for ((case, expectation) in cases) {
            val (expected, bytes) = expectation
            assertEquals(expected, problem(bytes), case)
        }
    }

    @Test
    fun endRecordsMustFitTheFile() {
        val entries = MixedChapter.entries()
        val cases = listOf(
            "comment longer than the rest of the file" to (Truncated to TestZip.archive(entries, Layout(comment = "abc".encodeToByteArray(), commentLengthDelta = 5))),
            "bytes after the comment" to (UnsupportedVariant to TestZip.archive(entries, Layout(comment = "abc".encodeToByteArray(), commentLengthDelta = -2))),
            "ZIP64 end record longer than recorded" to (CorruptDirectory to TestZip.archive(entries, Layout(zip64 = true, zip64RecordSizeDelta = 8))),
            "ZIP64 end record shorter than its fields" to (CorruptDirectory to TestZip.archive(entries, Layout(zip64 = true, zip64RecordSizeDelta = -8))),
        )
        assertEquals(cases.associate { (case, expectation) -> case to expectation.first }, cases.associate { (case, expectation) -> case to problemOrNull(expectation.second) })
    }

    @Test
    fun everyLocalHeaderAndPayloadMustLieInItsOwnPlace() {
        val page = png(4, 4)
        val notes = byteArrayOf(1, 2, 3)
        val pageRecord = 30 + "page-1.png".length + page.size
        val cases = listOf(
            "damaged page header" to listOf(Entry("page-1.png", page, localSignature = 0), Entry("notes.txt", notes)),
            "damaged header of an ignored entry" to listOf(Entry("page-1.png", page), Entry("notes.txt", notes, localSignature = 0)),
            "page payload running into the next entry" to listOf(Entry("page-1.png", page, compressedSize = page.size + 4L), Entry("notes.txt", notes)),
            "page payload running into the directory" to listOf(Entry("notes.txt", notes), Entry("page-1.png", page, compressedSize = page.size + 4L)),
            "ignored payload running into the directory" to listOf(Entry("page-1.png", page), Entry("notes.txt", notes, compressedSize = 40)),
            "ignored entry sharing a page's header" to listOf(Entry("page-1.png", page), Entry("notes.txt", notes, headerOffsetDelta = -pageRecord)),
            "page inside an ignored entry's payload" to listOf(
                Entry("notes.txt", notes, compressedSize = notes.size + pageRecord.toLong()),
                Entry("page-1.png", page),
                Entry("page-2.png", page),
            ),
        )
        assertEquals(cases.associate { it.first to CorruptDirectory }, cases.associate { (case, entries) -> case to problemOrNull(TestZip.archive(entries)) })
    }

    @Test
    fun everyDataDescriptorFormIsRead() {
        val expected = index(TestZip.archive(MixedChapter.entries())).pages
        for (descriptor in Descriptor.entries) {
            for (method in listOf(STORED, DEFLATED)) {
                val entries = (MixedChapter.entries(method) + Entry("notes.txt", byteArrayOf(1, 2, 3), method))
                    .map { Entry(it.name, it.data, it.method, descriptor = descriptor) }
                val bytes = TestZip.archive(entries.takeLast(1) + entries.dropLast(1))
                val pages = index(bytes).pages
                assertEquals(expected.map { it.copy(sourceOrdinal = it.sourceOrdinal + 1) }, pages, "$descriptor, method $method")
                val page = pages.first { it.entryName == "page-9.png" }
                assertContentEquals(MixedChapter.bytesOf("page-9.png"), readPage(bytes, page), "$descriptor, method $method")
            }
        }
    }

    @Test
    fun descriptorWhoseChecksumEqualsItsSignatureIsRead() {
        val page = png(4, 4)
        for (descriptor in Descriptor.entries) {
            val entries = listOf(
                Entry("page-1.png", page, descriptor = descriptor),
                Entry("notes.txt", byteArrayOf(1, 2, 3), crc = DESCRIPTOR_SIGNATURE, descriptor = descriptor),
                Entry("page-2.png", page, crc = DESCRIPTOR_SIGNATURE, descriptor = descriptor),
                Entry("page-3.png", page, DEFLATED, descriptor = descriptor),
            )
            assertEquals(listOf(null, ChecksumMismatch, null), index(TestZip.archive(entries)).pages.map { it.failure }, "$descriptor")
        }
    }

    @Test
    fun emptyZip64EntriesStillNeedEightByteDescriptorSizes() {
        val page = Entry("page.png", png(4, 4))
        for (method in listOf(STORED, DEFLATED)) {
            for ((layout, length) in listOf(Descriptor.Signed64 to 24, Descriptor.Unsigned64 to 20)) {
                fun archive(bytes: Int) = TestZip.archive(
                    listOf(Entry("notes.txt", ByteArray(0), method, descriptor = layout, descriptorLength = bytes), page),
                )
                assertEquals(null, problemOrNull(archive(length)))
                assertEquals(CorruptDirectory, problemOrNull(archive(length - 1)), "$layout, method $method")
            }
        }
    }

    @Test
    fun streamedZip64SizesMustBeEmptyOrMatchTheDirectory() {
        val page = Entry("page.png", png(4, 4), descriptor = Descriptor.Signed64)
        val archive = TestZip.archive(listOf(page))
        val sizesAt = 30 + page.nameBytes.size + 4
        for (offset in listOf(sizesAt, sizesAt + 8)) {
            val inconsistent = archive.copyOf().apply { this[offset] = 1 }
            assertEquals(CorruptDirectory, problemOrNull(inconsistent))
        }
    }

    @Test
    fun descriptorsMustFollowThePayloadAndMatchTheDirectory() {
        val page = png(4, 4)
        val notes = byteArrayOf(1, 2, 3)
        val cases = listOf(
            "page descriptor missing before the directory" to listOf(Entry("page-1.png", page), Entry("page-2.png", page, descriptor = Descriptor.Signed, descriptorLength = 0)),
            "ignored descriptor missing before the next entry" to listOf(Entry("notes.txt", notes, descriptor = Descriptor.Unsigned, descriptorLength = 0), Entry("page-1.png", page)),
            "deflated descriptor missing" to listOf(Entry("page-1.png", page, DEFLATED, descriptor = Descriptor.Signed, descriptorLength = 0), Entry("notes.txt", notes)),
            "signed descriptor cut short" to listOf(Entry("page-1.png", page), Entry("page-2.png", page, descriptor = Descriptor.Signed, descriptorLength = 15)),
            "ZIP64 descriptor cut short" to listOf(Entry("page-1.png", page), Entry("page-2.png", page, descriptor = Descriptor.Signed64, descriptorLength = 23)),
            "ignored ZIP64 descriptor cut short" to listOf(Entry("notes.txt", notes, descriptor = Descriptor.Unsigned64, descriptorLength = 19), Entry("page-1.png", page)),
            "signed descriptor with another checksum" to listOf(Entry("page-1.png", page, descriptor = Descriptor.Signed, descriptorCrc = TestZip.crcOf(page) xor 1)),
            "unsigned descriptor with another checksum" to listOf(Entry("notes.txt", notes, descriptor = Descriptor.Unsigned, descriptorCrc = 0), Entry("page-1.png", page)),
            "ZIP64 descriptor with another checksum" to listOf(Entry("notes.txt", notes, descriptor = Descriptor.Signed64, descriptorCrc = 0), Entry("page-1.png", page)),
        )
        assertEquals(cases.associate { it.first to CorruptDirectory }, cases.associate { (case, entries) -> case to problemOrNull(TestZip.archive(entries)) })
    }

    @Test
    fun localHeadersMustAgreeWithTheDirectory() {
        val page = png(4, 4)
        val notes = byteArrayOf(1, 2, 3)
        fun withPage(entry: Entry) = listOf(Entry("page-1.png", page), entry, Entry("page-3.png", page))
        val cases = listOf(
            "page named differently" to withPage(Entry("page-2.png", page, localNameBytes = "page-2.jpg".encodeToByteArray())),
            "ignored entry named differently" to withPage(Entry("notes.txt", notes, localNameBytes = "notes.text".encodeToByteArray())),
            "page with another method" to withPage(Entry("page-2.png", page, localMethod = DEFLATED)),
            "ignored entry with another method" to withPage(Entry("notes.txt", notes, DEFLATED, localMethod = STORED)),
            "descriptor announced only locally" to withPage(Entry("page-2.png", page, localFlags = UTF8_NAMES or DATA_DESCRIPTOR)),
            "descriptor announced only in the directory" to withPage(Entry("page-2.png", page, DEFLATED, descriptor = Descriptor.Signed, localFlags = UTF8_NAMES)),
            "UTF-8 names announced only locally" to withPage(Entry("page-2.png", page, flags = 0, localFlags = UTF8_NAMES)),
            "ignored entry encrypted only locally" to withPage(Entry("notes.txt", notes, localFlags = UTF8_NAMES or ENCRYPTED)),
            "page with another local checksum" to withPage(Entry("page-2.png", page, localCrc = TestZip.crcOf(page) xor 1)),
            "ignored entry with another local checksum" to withPage(Entry("notes.txt", notes, localCrc = 0)),
            "page with another local size" to withPage(Entry("page-2.png", page, localSize = page.size + 1L)),
        )
        assertEquals(cases.associate { it.first to CorruptDirectory }, cases.associate { (case, entries) -> case to problemOrNull(TestZip.archive(entries)) })
    }

    @Test
    fun archivesFromStandardWritersAreRead() {
        val expected = index(TestZip.archive(MixedChapter.entries())).pages
        val archives = listOf(
            "JDK, deflated with descriptors" to JdkZip.write(MixedChapter.files, ZipEntry.DEFLATED),
            "JDK, stored" to JdkZip.write(MixedChapter.files, ZipEntry.STORED),
            "Commons Compress, streamed with descriptors" to CommonsZip.stream(MixedChapter.files, Zip64Mode.AsNeeded),
            "Commons Compress, streamed with ZIP64 descriptors" to CommonsZip.stream(MixedChapter.files, Zip64Mode.Always),
            "Commons Compress, ZIP64 sizes in the local headers" to CommonsZip.seekable(MixedChapter.files, Zip64Mode.Always),
        )
        for ((writer, bytes) in archives) {
            val pages = index(bytes).pages
            assertEquals(expected, pages, writer)
            assertContentEquals(MixedChapter.bytesOf("page-9.png"), readPage(bytes, pages.first { it.entryName == "page-9.png" }), writer)
        }
        val descriptorAndZip64Fields = listOf(true to false, false to false, true to false, true to true, false to true)
        assertEquals(archives.map { it.first }.zip(descriptorAndZip64Fields), archives.map { (writer, bytes) -> writer to firstLocalHeader(bytes) })
    }

    /** Whether the first local header announces a data descriptor, and whether it has a ZIP64 extra field. */
    private fun firstLocalHeader(bytes: ByteArray): Pair<Boolean, Boolean> {
        val extraStart = 30 + bytes.int16(26)
        val extraEnd = extraStart + bytes.int16(28)
        val fields = generateSequence(extraStart) { it + 4 + bytes.int16(it + 2) }.takeWhile { it < extraEnd }
        return (bytes.int16(6) and DATA_DESCRIPTOR != 0) to fields.any { bytes.int16(it) == 1 }
    }

    private fun ByteArray.int16(at: Int): Int = (this[at].toInt() and 0xFF) or (this[at + 1].toInt() and 0xFF shl 8)

    @Test
    fun namesAreTheArchivesOwnBytesDecodedAsUtf8() {
        val page = png(4, 4)
        val fat = TestZip.archive(
            listOf(
                Entry("sub\\1.png", page, madeBy = TestZip.FAT),
                Entry("sub/2.png", page, madeBy = TestZip.FAT),
                Entry("caf\u00e9\\3.png", page, flags = 0, madeBy = TestZip.FAT),
            ),
        )
        val pages = index(fat).pages.sortedBy { it.sourceOrdinal }
        assertEquals(listOf("sub\\1.png", "sub/2.png", "caf\u00e9\\3.png"), pages.map { it.entryName })
        assertContentEquals(page, readPage(fat, pages.first()))

        val invalid = byteArrayOf('p'.code.toByte(), 0xC3.toByte(), 0x28, '.'.code.toByte(), 'p'.code.toByte(), 'n'.code.toByte(), 'g'.code.toByte())
        val cases = listOf(
            "page with the UTF-8 flag" to Entry("page-2.png", page, nameBytes = invalid),
            "page without the UTF-8 flag" to Entry("page-2.png", page, flags = 0, nameBytes = invalid),
            "ignored entry" to Entry("notes.txt", byteArrayOf(1), nameBytes = byteArrayOf('n'.code.toByte(), 0xFF.toByte())),
        )
        val outcomes = cases.associate { (case, entry) -> case to problemOrNull(TestZip.archive(listOf(Entry("page-1.png", page), entry))) }
        assertEquals(cases.associate { it.first to UnsupportedNameEncoding }, outcomes)
    }

    @Test
    fun zip64EndRecordsAndCommentsAreRead() {
        val expected = index(TestZip.archive(MixedChapter.entries())).pages

        assertEquals(expected, index(TestZip.archive(MixedChapter.entries(), Layout(zip64 = true))).pages)
        assertEquals(expected, index(TestZip.archive(MixedChapter.entries(), Layout(comment = "a comment".encodeToByteArray()))).pages)
    }

    @Test
    fun entryAndDirectoryLimitsAreCheckedBeforeReadingTheDirectory() {
        val padding = Entry("padding.bin", ByteArray(100_000))
        val pages = (1..6).map { Entry("page-$it.png", png(4, 4)) }
        val bytes = TestZip.archive(listOf(padding) + pages)
        val cases = listOf(
            TooManyEntries to ChapterIndexLimits(maxEntries = 6),
            DirectoryTooLarge to ChapterIndexLimits(maxDirectoryBytes = 100),
        )
        for ((expected, limits) in cases) {
            val archive = TrackedArchive(bytes)
            val failure = assertFailsWith<ChapterContainerException> {
                runBlocking { LocalChapterIndexer(limits).indexArchive(null, archive::open) }
            }
            assertEquals(expected, failure.problem)
            archive.assertClosed()
            val channel = archive.channels.single()
            assertTrue(channel.bytesRead <= 22 + 0xFFFF + 4, "Only the end records are read, not ${channel.bytesRead} bytes")
            assertTrue(channel.lowestReadPosition >= bytes.size - (22 + 0xFFFF), "Reads stay near the end of the file")
        }
        assertEquals(6, index(bytes).pages.size)
    }

    @Test
    fun declaredSizesAreCheckedBeforeReadingEntries() {
        val pages = (1..4).map { Entry("page-$it.png", png(4, 4, label = "x".repeat(1000))) }
        val bytes = TestZip.archive(pages)
        val size = pages[0].data.size

        assertEquals(EntryTooLarge, problem(bytes, ChapterIndexLimits(maxEntryBytes = size - 1)))
        assertEquals(TotalTooLarge, problem(bytes, ChapterIndexLimits(maxTotalBytes = 4L * size - 1)))
        assertEquals(4, index(bytes, ChapterIndexLimits(maxEntryBytes = size, maxTotalBytes = 4L * size)).pages.size)
    }

    @Test
    fun entryExpandingBeyondItsRecordedSizeStopsAtThatSize() {
        val expanded = 64L * 1024 * 1024
        val bomb = Entry("page-2.png", ByteArray(0), DEFLATED, crc = 0, size = 1000, compressed = TestZip.deflateZeros(expanded))
        val pages = listOf(Entry("page-1.png", png(4, 4)), bomb, Entry("page-3.png", png(4, 4)))
        val limits = ChapterIndexLimits(maxEntryBytes = 1024 * 1024, maxTotalBytes = 2L * 1024 * 1024)

        val index = index(TestZip.archive(pages), limits)

        assertEquals(listOf(null, UnreadableData, null), index.pages.map { it.failure })
        assertEquals(1001, index.pages[1].byteCount)
        assertNull(index.pages[1].contentSha256)
    }

    @Test
    fun entriesShorterThanRecordedOrWithCorruptDataFailAlone() {
        val page = png(4, 4)
        for (descriptor in listOf(null) + Descriptor.entries) {
            val pages = listOf(
                Entry("page-1.png", page, descriptor = descriptor),
                Entry("page-2.png", page, size = page.size + 5L, descriptor = descriptor),
                Entry("page-3.png", page, DEFLATED, compressed = byteArrayOf(-1, -1, -1, -1), descriptor = descriptor),
                Entry("page-4.png", page, DEFLATED, crc = TestZip.crcOf(page) xor 1, descriptor = descriptor),
                Entry("page-5.png", page, DEFLATED, descriptor = descriptor),
            )

            val index = index(TestZip.archive(pages))

            assertEquals(listOf(null, UnreadableData, UnreadableData, ChecksumMismatch, null), index.pages.map { it.failure }, "$descriptor")
        }
    }

    private companion object {
        const val DESCRIPTOR_SIGNATURE = 0x08074b50L
    }

    private fun ByteArray.int32(at: Int): Int =
        (this[at].toInt() and 0xFF) or (this[at + 1].toInt() and 0xFF shl 8) or
            (this[at + 2].toInt() and 0xFF shl 16) or (this[at + 3].toInt() and 0xFF shl 24)
}
