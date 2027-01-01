package app.renkan.backup

import java.io.FileNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidScheduleSupportTest {
    private val storage = "com.android.externalstorage.documents"

    @Test
    fun onlyThisDevicesStorageFromAndroid11CanTakeCopies() {
        assertTrue(treeReportsSpace(30, storage))
        assertTrue(treeReportsSpace(37, storage))
        assertFalse(treeReportsSpace(29, storage))
        assertFalse(treeReportsSpace(26, storage))
        for (other in listOf(null, "", "com.google.android.apps.docs.storage", "com.android.providers.downloads.documents", "$storage.x")) {
            assertFalse(treeReportsSpace(37, other), "$other")
        }
    }

    @Test
    fun aTreeVolumeIsMountedOnlyWhenExactlyOneVolumeMatchesIt() {
        val primary = StoredVolume(null, primary = true, mounted = true)
        val card = StoredVolume("1A2B-3C4D", primary = false, mounted = true)
        val ejected = StoredVolume("5E6F-7A8B", primary = false, mounted = false)
        val volumes = listOf(primary, card, ejected)
        assertEquals(true, treeVolumeMounted("primary", volumes))
        assertEquals(true, treeVolumeMounted("1a2b-3c4d", volumes))
        assertEquals(false, treeVolumeMounted("5E6F-7A8B", volumes))
        assertNull(treeVolumeMounted("9999-0000", volumes))
        assertNull(treeVolumeMounted("1A2B-3C4D", volumes + card))
        assertNull(treeVolumeMounted("primary", emptyList()))
        assertNull(treeVolumeMounted("1A2B-3C4D", listOf(StoredVolume("1A2B-3C4D", primary = true, mounted = true))))
    }

    @Test
    fun onlyAProviderThatSaysTheFolderIsMissingOnAMountedVolumeMakesItGone() {
        val missing = { throw FileNotFoundException() }
        assertTrue(treeFolderGone({ true }, missing))
        // A provider whose process died: ContentResolver.call answers null, and findDocumentPath then throws.
        assertFalse(treeFolderGone({ true }) { throw NullPointerException() })
        // A provider that answered without a path, as an empty result or a target before Android 8 reads.
        assertFalse(treeFolderGone({ true }) { null })
        assertFalse(treeFolderGone({ true }) { throw IllegalStateException() })
        assertFalse(treeFolderGone({ true }) { throw SecurityException() })
        assertFalse(treeFolderGone({ true }) { "primary:Backups" })
        assertFalse(treeFolderGone({ false }, missing))
        assertFalse(treeFolderGone({ null }, missing))
        var mounted = true
        assertFalse(treeFolderGone({ mounted }) { mounted = false; throw FileNotFoundException() })
    }

    @Test
    fun askingWhetherAFolderIsGoneMakesNoProviderCallOffAMountedVolume() {
        var asked = false
        assertFalse(treeFolderGone({ null }) { asked = true })
        assertFalse(treeFolderGone({ false }) { asked = true })
        assertFalse(asked)
    }
}
