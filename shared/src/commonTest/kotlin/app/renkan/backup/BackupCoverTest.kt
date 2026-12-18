package app.renkan.backup

import app.renkan.catalog.proto
import app.renkan.library.storage.ImportOutcome
import app.renkan.library.storage.ImportRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** A cover address is kept only as inert text. Keeping it permits no request. */
class BackupCoverTest {

    private class Place(val field: Int, val loss: String, val read: (ImportedSeries) -> String?)

    private val places = listOf(
        Place(9, "cover") { it.coverAddress },
        Place(603, "customCover") { it.customDetails.coverAddress },
    )

    private fun files(cover: Fields): Map<String, Fields> = earlyFiles(inSeries = cover) + ("modern" to { series(7, "s") { cover() } })

    private fun BackupDecoding.Decoded.leftOut() = report.losses.filter { it.reason == LossReason.NotImported }

    @Test
    fun oneCustomDetailsRecordSurvivesDiscardingItsOnlyField() = decoding {
        suspend fun checkCover(address: String?, otherDetail: Boolean = false) {
            val result = decoded(AndroidBackupApp.Komikku) {
                series(7, "s") {
                    if (address != null) {
                        text(9, address)
                        text(603, address)
                    }
                    if (otherDetail) text(800, "Custom title")
                }
            }
            val retained = address?.takeIf { it.startsWith("https://") }
            val rejected = !address.isNullOrBlank() && retained == null
            val expectedLosses = if (rejected) listOf(
                BackupLoss(BackupGroup.Series, "cover", LossReason.NotImported, 1),
                BackupLoss(BackupGroup.Series, "customCover", LossReason.NotImported, 1),
            ) else emptyList()
            assertEquals(expectedLosses, result.leftOut())
            assertEquals(retained, result.snapshot.series.single().customDetails.coverAddress)
            val contents = androidContents(result)
            val shown = previewOf(contents, PreviewSelection(DefaultGroups), emptyList())
            val one = mapOf(ImportOutcome.Unsupported to 1)
            assertEquals(one.takeIf { address != null || otherDetail }, shown.importCounts()[ImportRecord.CustomDetails])
            assertEquals(one.takeIf { retained != null }, shown.importCounts()[ImportRecord.TitleField])
            val restore = freshRestoreOf(contents, shown, BackupLimits())
            assertEquals(shown.importCounts(), restore.counts)
            assertEquals("s", restore.titles.single().facts.seriesKey)
        }
        for (address in listOf(null, "", "  ", "/discarded.jpg", "https://example.org/c")) checkCover(address)
        checkCover("/discarded.jpg", otherDetail = true)
    }

    @Test
    fun comparisonSeesADiscardedCustomCoverButCannotDistinguishRejectedAddresses() = decoding {
        suspend fun snapshot(address: String?) = decoded(AndroidBackupApp.Komikku) {
            series(7, "s") { if (address != null) text(603, address) }
        }.snapshot
        val rejected = snapshot("/discarded.jpg")
        val difference = FieldDifference(RecordIdentity.Series(seriesKey(7, "s")), "customDetails")
        assertEquals(listOf(difference), compareSnapshots(snapshot(null), rejected).differences)
        assertEquals(emptyList(), compareSnapshots(snapshot("/other.jpg"), rejected).differences)
    }

    @Test
    fun webAddressesAreKeptAsStored() = decoding {
        val addresses = listOf(
            "https://example.org/c", "http://example.org/c.jpg", "HTTPS://Example.org/C", "https://example.org", "http://192.0.2.7:25600/api/c/1?size=2&v=a%20b",
            "http://[2001:db8::1]:8080/c", "http://nas:8080/c", "https://example.org/@reader/c", "https://example.org/c?by=a@b.example",
            "https://example.org:000443/c", "https://example.org:000443", "http://[2001:db8::1]:0008080/c", "https://example.org:00065535/c?port=000443#000443",
            "https://example.org:${"0".repeat(5_000)}443/c",
            "https://example.org/漫画/第1巻/表紙.jpg", "https://example.org/c?title=ワンピース&v=1", "https://example.org/обложка/😀.jpg", "https://example.org/第1巻\u3000表紙.jpg", "https://example.org/c#表紙",
            "https://example.org/%E6%BC%AB%e7%94%bb/a%20b.jpg?title=%E6%BC%AB%20%e7%94%bb",
        )
        for (place in places) {
            for (address in addresses) {
                for ((layout, fields) in files { text(place.field, address) }) {
                    val result = decoded(fields = fields)
                    assertEquals(address, place.read(result.snapshot.series.single()), "${place.loss}, $layout")
                    assertEquals(emptyList(), result.leftOut(), "$address, $layout")
                }
            }
        }
    }

    @Test
    fun everyOtherAddressIsLeftOutAndCountedWithoutItsText() = decoding {
        val addresses = listOf(
            "/storage/emulated/0/Library/One/cover.jpg", "cover.jpg", "C:\\Library\\cover.jpg", "file:///storage/emulated/0/cover.jpg", "FILE:///cover.jpg",
            "content://com.example.files/document/7", "android.resource://com.example/1", "custom://7/cover", "data:image/png;base64,AAAA", "ftp://example.org/c",
            "//example.org/c", "example.org/c", "https:", "https://", "https:///c", "https:example.org/c", "https:/example.org/c", "https://?c", "https://:443/c",
            "https://reader:secret@example.org/c", "https://reader@example.org/c", "https://@example.org/c", "https://example.org\\@other.example/c",
            "https://example.org:port/c", "https://example.org:65536/c", "https://example.org:00065536/c", "https://example.org:0/c", "https://example.org:${"0".repeat(5_000)}/c",
            "https://example.org:${"9".repeat(5_000)}/c", "https://example.org:/c", "https://example.org:000443x/c", "https://example.org:+00443/c", "https://example.org:000４43/c",
            "https://reader:000443@example.org/c", "https://reader@example.org:000443/c", "http://[00001::1]:000443/c", "http://[::1]x:000443/c", "http://[2001:000443/c",
            "http://2001:db8::000443/c", "http://[2001:db8::1/c", "https://exa mple.org/c", " https://example.org/c", "https://example.org/c\n",
            "https://example.org/\u0000c", "https://example.org/\tc", "https://example.org/\u007Fc", "https://example.org/c?v=\u0085",
            "https://example.org/a b.jpg", "https://example.org/漫画 1.jpg", "https://example.org/c?title=a b", "https://bücher.example/c",
            "https://example.org/%", "https://example.org/%2", "https://example.org/%zz/表紙.jpg", "https://example.org/c?v=%", "https://example.org/c?title=漫画%G1", "https://example.org/c#a b",
        )
        for (place in places) {
            for (address in addresses) {
                for ((layout, fields) in files { text(place.field, address) }) {
                    val result = decoded(fields = fields)
                    assertNull(place.read(result.snapshot.series.single()), "$address, $layout")
                    assertEquals(listOf(BackupLoss(BackupGroup.Series, place.loss, LossReason.NotImported, 1)), result.leftOut(), "$address, $layout")
                    assertFalse(address in result.toString(), "$address, $layout")
                }
            }
        }
    }

    @Test
    fun blankAddressesAreLeftOutWithoutALoss() = decoding {
        for (place in places) {
            for (blank in listOf("", " ", "\n\t")) {
                for ((layout, fields) in files { text(place.field, blank) }) {
                    val result = decoded(fields = fields)
                    assertNull(place.read(result.snapshot.series.single()), "${place.loss}, $layout")
                    assertEquals(emptyList(), result.leftOut(), "${place.loss}, $layout")
                }
            }
        }
    }

    @Test
    fun eachAddressLeftOutIsCounted() = decoding {
        val result = decoded {
            series(7, "a") { text(9, "/a.jpg"); text(603, "file:///a.jpg") }
            series(7, "b") { text(9, "/b.jpg"); text(603, "https://example.org/b") }
            series(7, "c") { text(9, "https://example.org/c") }
        }
        assertEquals(listOf(null, null, "https://example.org/c"), result.snapshot.series.map { it.coverAddress })
        assertEquals(listOf(null, "https://example.org/b", null), result.snapshot.series.map { it.customDetails.coverAddress })
        assertEquals(
            listOf(BackupLoss(BackupGroup.Series, "cover", LossReason.NotImported, 2), BackupLoss(BackupGroup.Series, "customCover", LossReason.NotImported, 1)),
            result.report.losses,
        )
    }

    /** A cover that is left out still tells which layout the file has. */
    @Test
    fun anOwnCoverThatIsLeftOutStillContradictsMihon() = decoding {
        listOf("", "/own.jpg", "https://example.org/own").forEach { address ->
            val bytes = proto { series(7, "s") { text(603, address) } }
            assertEquals(BackupProblem.AppContradicted, problem(bytes, AndroidBackupApp.Mihon))
            assertEquals(AndroidBackupApp.Komikku, (decode(bytes) as BackupDecoding.Decoded).snapshot.app)
        }
    }
}
