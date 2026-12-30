package app.renkan.backup

import android.provider.MediaStore
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException

class AndroidTreeSpaceTest {
    private val primary = MediaStore.VOLUME_EXTERNAL_PRIMARY
    private val removable = "abcd-1234"

    @Test
    fun folderLabelsDistinguishRemovableStorageFromTheDevice() {
        assertEquals("Backups", storageTreeLabel("primary:Backups"))
        assertEquals("Top folder of the device's storage", storageTreeLabel("primary:"))
        assertEquals("Backups on 1A2B-3C4D", storageTreeLabel("1A2B-3C4D:Backups"))
        assertEquals("Top folder of 1A2B-3C4D", storageTreeLabel("1A2B-3C4D:"))
    }

    @Test
    fun onlyTheSelectedVolumeIsMeasuredAndEachCheckIsFresh() {
        var bytes = 150L
        val volumes = listOf(
            TreeVolume(primary, primary = true, mounted = true) { error("wrong volume") },
            TreeVolume(removable, primary = false, mounted = true) { bytes },
        )
        assertEquals(150L, treeSpace({ removable }) { volumes })
        bytes = 0
        assertEquals(0L, treeSpace({ removable }) { volumes })
        bytes = -1
        assertNull(treeSpace({ removable }) { volumes })
        assertEquals(80L, treeSpace({ primary }) { listOf(TreeVolume(primary, true, true) { 80L }) })
    }

    @Test
    fun unknownSyntheticMismatchedAndAmbiguousVolumesNeverUseDefaultStorage() {
        var measured = false
        fun volume(name: String?, primary: Boolean = false, mounted: Boolean = true) =
            TreeVolume(name, primary, mounted) { measured = true; 50L }
        for (name in listOf(null, "", " ", MediaStore.VOLUME_EXTERNAL, MediaStore.VOLUME_INTERNAL)) {
            assertNull(treeSpace({ name }) { listOf(volume(name)) })
        }
        assertNull(treeSpace({ primary }) { listOf(volume(removable)) })
        assertNull(treeSpace({ removable }) { listOf(volume(primary, primary = true)) })
        assertNull(treeSpace({ removable }) { listOf(volume(removable), volume(removable)) })
        assertNull(treeSpace({ removable }) { listOf(volume(removable, mounted = false)) })
        assertNull(treeSpace({ removable }) { listOf(volume(removable, primary = true)) })
        assertNull(treeSpace({ primary }) { listOf(volume(primary)) })
        assertEquals(false, measured)
    }

    @Test
    fun unavailableSpaceAndProviderFailuresRemainUnknown() {
        val missing = treeSpace({ primary }) { listOf(TreeVolume(primary, true, true) { null }) }
        assertNull(missing)
        assertNull(treeSpace({ throw IllegalArgumentException() }) { emptyList() })
        assertNull(treeSpace({ primary }) { throw IllegalStateException() })
        assertNull(treeSpace({ primary }) { listOf(TreeVolume(primary, true, true) { throw IOException() }) })
    }

    @Test
    fun accessLossAndCancellationStillReachTheSchedule() {
        assertFailsWith<SecurityException> { treeSpace({ throw SecurityException() }) { emptyList() } }
        assertFailsWith<FileNotFoundException> { treeSpace({ throw FileNotFoundException() }) { emptyList() } }
        assertFailsWith<CancellationException> { treeSpace({ primary }) { throw CancellationException() } }
    }
}
