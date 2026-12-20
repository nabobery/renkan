package app.renkan.android

import android.provider.DocumentsContract
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

class ChapterGrantTest {
    /** Pass the tree document ID of a folder added through DocumentsUI before restarting the app. */
    @Test
    fun pickedChapterKeepsReadAccessAfterStartup() = runBlocking<Unit> {
        val id = InstrumentationRegistry.getArguments().getString("renkan.chapterTree")
        assumeNotNull(id)
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RenkanApplication
        withTimeout(15_000) { app.library.state.first { it.loaded } }
        val grant = app.contentResolver.persistedUriPermissions.single {
            DocumentsContract.isTreeUri(it.uri) && DocumentsContract.getTreeDocumentId(it.uri) == id
        }
        assertTrue(grant.isReadPermission)
        assertFalse(grant.isWritePermission)
        Log.i("ChapterGrantTest", "Persisted chapter after startup read=${grant.isReadPermission} write=${grant.isWritePermission}")
    }
}
