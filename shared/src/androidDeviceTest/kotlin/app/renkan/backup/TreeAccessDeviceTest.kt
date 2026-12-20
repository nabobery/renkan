package app.renkan.backup

import android.content.ContentResolver
import android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION as READ
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION as WRITE
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.library.access.TreeAccess
import app.renkan.library.access.TreeJournal
import app.renkan.library.access.TreePermissions
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex

class TreeAccessDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val authority = "${context.packageName}.picked"

    private fun tree(id: String) = DocumentsContract.buildTreeDocumentUri(authority, id)
    private val chapter = tree("chapter")
    private val backup = tree("backup")
    private val refused = tree("refused")

    private fun offer(uri: Uri, modes: Int) {
        context.grantUriPermission(context.packageName, uri, modes or FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    private val grants = TestTreePermissions(resolver) { it.authority == authority }

    private fun checkGrants(step: String, reads: Set<Uri>, writes: Set<Uri>) {
        assertEquals(reads.map { it.toString() }.toSet(), grants.held(), step)
        assertEquals(writes.map { it.toString() }.toSet(), grants.heldWrites(), step)
        Log.i("TreeAccessTest", "$step reads=${reads.map { it.lastPathSegment }} writes=${writes.map { it.lastPathSegment }}")
    }

    @Test
    fun restartRemovalFailedReplacementAndRevocation() = runBlocking<Unit> {
        val directory = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "tree-test")
        val path = directory.resolve("journal")
        var bindings = setOf(chapter.toString())
        fun restart() = TreeAccess(grants, TreeJournal(path), Mutex()) { bindings }
        fun settings(uri: Uri) = Properties().apply { setProperty("tree", uri.toString()) }
        try {
            offer(chapter, READ)
            resolver.takePersistableUriPermission(chapter, READ)
            offer(backup, READ or WRITE)
            restart().replace(settings(backup))
            restart().settle()
            checkGrants("restart", setOf(chapter, backup), setOf(backup))

            offer(refused, READ)
            assertFailsWith<SecurityException> { restart().replace(settings(refused)) }
            checkGrants("failed pick", setOf(chapter, backup), setOf(backup))

            bindings = emptySet()
            restart().settle()
            checkGrants("removed binding", setOf(backup), setOf(backup))

            bindings = setOf(chapter.toString())
            offer(chapter, READ)
            resolver.takePersistableUriPermission(chapter, READ)
            context.revokeUriPermission(backup, READ or WRITE)
            restart().settle()
            checkGrants("revoked backup", setOf(chapter), emptySet())

            offer(chapter, READ or WRITE)
            restart().replace(settings(chapter))
            checkGrants("shared tree", setOf(chapter), setOf(chapter))
            restart().replace(null)
            checkGrants("disabled shared tree", setOf(chapter), emptySet())
        } finally {
            for (uri in listOf(chapter, backup, refused)) context.revokeUriPermission(uri, READ or WRITE)
            Files.deleteIfExists(path)
            Files.deleteIfExists(directory)
        }
    }
}

/** Restrict reconciliation to the grants issued for this test. */
internal class TestTreePermissions(
    private val resolver: ContentResolver,
    private val includes: (Uri) -> Boolean,
) : TreePermissions {
    private fun persisted() = resolver.persistedUriPermissions.filter { includes(it.uri) }

    override fun held() = persisted().filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
    override fun heldWrites() = persisted().filter { it.isWritePermission }.map { it.uri.toString() }.toSet()
    override fun takeTree(tree: String) = resolver.takePersistableUriPermission(Uri.parse(tree), READ or WRITE)
    override fun release(grant: String) = resolver.releasePersistableUriPermission(Uri.parse(grant), READ)
    override fun releaseWrite(tree: String) = resolver.releasePersistableUriPermission(Uri.parse(tree), WRITE)
}
