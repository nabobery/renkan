package app.renkan.backup

import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.index.withBlockingCalls
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue

class AndroidTreeSpaceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val authority = "com.android.externalstorage.documents"
    private val id = "primary:Documents/Example"
    private val tree = DocumentsContract.buildTreeDocumentUri(authority, id)

    @Test
    fun onlyTheExactExternalStorageTreeCanUseVolumeSpace() = runBlocking<Unit> {
        val other = DocumentsContract.buildTreeDocumentUri("${context.packageName}.picked", id)
        val child = DocumentsContract.buildDocumentUriUsingTree(tree, "$id/child")
        withBlockingCalls { calls ->
            for (uri in listOf(other, child, tree.buildUpon().query("x=1").build())) {
                assertNull(AndroidTreeDocuments(context, uri.toString(), calls).available())
            }
            val injected = AndroidTreeDocuments(context.contentResolver, tree.toString(), calls) {
                assertEquals(tree, it)
                75L
            }
            assertEquals(75L, injected.available())
        }
    }

    @Test
    fun onlyOneCompleteWritableDirectoryWithTheChosenIdQualifies() {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        val create = Document.FLAG_DIR_SUPPORTS_CREATE
        fun row(document: String? = id, type: String? = Document.MIME_TYPE_DIR, flags: Any? = create) =
            arrayOf<Any?>(document, type, flags)
        fun accepts(vararg rows: Array<Any?>): Boolean = MatrixCursor(columns).use { cursor ->
            for (row in rows) cursor.addRow(row)
            cursor.isWritableTree(id)
        }
        assertTrue(accepts(row()))
        assertFalse(accepts())
        assertFalse(accepts(row(), row()))
        assertFalse(accepts(row("other")))
        assertFalse(accepts(row(null)))
        assertFalse(accepts(row(type = null)))
        assertFalse(accepts(row(type = "text/plain")))
        assertFalse(accepts(row(flags = null)))
        assertFalse(accepts(row(flags = create.toString())))
        assertFalse(accepts(row(flags = -1)))
        assertFalse(accepts(row(flags = (1L shl 32) + create)))
        assertFalse(accepts(row(flags = create or Document.FLAG_PARTIAL)))
        assertFalse(accepts(row(flags = create or Document.FLAG_VIRTUAL_DOCUMENT)))
        assertFalse(accepts(row(flags = 0)))
        assertFalse(MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID)).use {
            it.addRow(arrayOf(id))
            it.isWritableTree(id)
        })
        assertFalse(MatrixCursor(columns + Document.COLUMN_DOCUMENT_ID).use {
            it.addRow(row() + "other")
            it.isWritableTree(id)
        })
        val errors = listOf(
            Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) },
            Bundle().apply { putString(DocumentsContract.EXTRA_LOADING, "yes") },
            Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "error") },
        )
        for (error in errors) {
            MatrixCursor(columns).use {
                it.addRow(row())
                it.extras = error
                assertFalse(it.isWritableTree(id))
            }
        }
    }

    @Test
    fun mediaMappingRequiresASpecificFileItem() {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        val name = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val item = MediaStore.Files.getContentUri(name, 9L)
        assertEquals(name, mediaVolume(item))
        assertNull(mediaVolume(null))
        assertNull(mediaVolume(MediaStore.Files.getContentUri(name)))
        assertNull(mediaVolume(item.buildUpon().authority("other").build()))
        assertNull(mediaVolume(item.buildUpon().appendPath("extra").build()))
        assertNull(mediaVolume(Uri.parse("content://media/$name/file/invalid")))
        assertNull(mediaVolume(MediaStore.Files.getContentUri(name, -1L)))
        assertFailsWith<CancellationException> { treeSpace({ throw OperationCanceledException() }) { emptyList() } }
    }

    @Test
    fun indexedTestFolderRequiresPersistedReadAndWrite() = runBlocking<Unit> {
        val folder = InstrumentationRegistry.getArguments().getString("renkan.spaceFolder")
        assumeTrue(folder != null && Build.VERSION.SDK_INT >= 30)
        require(Regex("RenkanCopyTest-[a-zA-Z0-9]+").matches(requireNotNull(folder)))
        val folderId = "primary:Documents/$folder"
        val selected = DocumentsContract.buildTreeDocumentUri(authority, folderId)
        val reference = selected.toString()
        val grants = TestTreePermissions(context.contentResolver) { it == selected }
        check(context.contentResolver.persistedUriPermissions.none { it.uri == selected })
        val intent = Intent(context, CopyFolderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as CopyFolderActivity
        try {
            instrumentation.runOnMainSync { activity.pick(folderId) }
            check(withTimeout(120_000) { activity.picked.await() } == selected)
            grants.takeTree(reference)
            withBlockingCalls { calls ->
                val documents = AndroidTreeDocuments(context, reference, calls)
                assertTrue(assertNotNull(documents.available()) >= 0L)
                grants.releaseWrite(reference)
                assertFailsWith<SecurityException> { documents.available() }
            }
        } finally {
            instrumentation.runOnMainSync { activity.finishPicking() }
            if (reference in grants.heldWrites()) grants.releaseWrite(reference)
            if (reference in grants.held()) grants.release(reference)
        }
    }
}
