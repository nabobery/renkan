package app.renkan.backup

import app.renkan.catalog.proto
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

class SearchMemoryTest {
    @Test
    fun smallDocumentsAndWideTextFitTheScaledPreview() = decoding {
        val limits = PreviewLimits.within(64L * 1024 * 1024)
        for ((count, query, filters) in listOf(
            Triple(limits.backup.maxRecords / 3, "", "[]"),
            Triple(512, "界".repeat(341), "[" + " ".repeat(16 * 1024 - 2) + "]"),
        )) {
            lateinit var contents: BackupContents
            decodeMeasured("searches ($count)", limits.reservedBytes, { output ->
                GZIPOutputStream(output).use { stream ->
                    repeat(count) { index ->
                        stream.write(proto { generatedSearch(index.toLong(), query, filters) })
                    }
                }
            }) { file ->
                val result = CompressedBackup(limits.backup).decode { file.inputStream() }
                check(result is BackupDecoding.Decoded) { (result as BackupDecoding.Refused).problem.toString() }
                contents = androidContents(result, isSizeKnown = true, limits = limits.backup)
                result
            }
            val shown = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
            assertEquals(count, shown.groups.single { it.group == PreviewGroup.SavedSearches }.count.included)
        }
    }
}
