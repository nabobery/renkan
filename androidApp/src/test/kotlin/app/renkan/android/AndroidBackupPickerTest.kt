package app.renkan.android

import app.renkan.backup.PickedBackup
import app.renkan.library.access.PickOwners
import java.io.InputStream
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class AndroidBackupPickerTest {
    private val owners = PickOwners<Launcher, URI>()
    private val owner = owners.open()
    private val launches = mutableListOf<Launcher>()
    private val launch: (Launcher) -> Boolean = { launches.add(it) }
    private val files = owner.backupFiles(Dispatchers.Unconfined, URI::getScheme) { TemporaryDocument(it.path) }

    private class TemporaryDocument(private val content: String) : PickedBackup {
        override suspend fun <T> read(block: suspend (InputStream, Long?) -> T): T =
            content.byteInputStream().use { block(it, null) }
    }

    @Test
    fun aRestoreThatLostItsWindowWhileQueuedDoesNotLaunch() = runBlocking {
        owner.attach(launch)
        val earlier = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
        earlier.cancelAndJoin()
        var current = true
        var claims = 0
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            files.pick {
                claims++
                current
            }
        }
        assertEquals(0, claims)
        current = false
        owner.deliver(Launcher.Backup, URI("content://provider/late"))
        assertNull(withTimeout(5_000) { queued.await() })
        assertEquals(1, claims)
        assertEquals(listOf(Launcher.Backup), launches)

        val next = async(start = CoroutineStart.UNDISPATCHED) { files.pick { true } }
        assertEquals(listOf(Launcher.Backup, Launcher.Backup), launches)
        owner.deliver(Launcher.Backup, URI("content://provider/next"))
        val picked = assertNotNull(withTimeout(5_000) { next.await() })
        assertEquals("/next", picked.read { stream, _ -> stream.bufferedReader().readText() })
    }

    @Test
    fun theChoosingActivityGetsItsOwnTemporaryDocumentAcrossRecreation() = runBlocking {
        owner.attach(launch)
        val other = owners.open()
        other.attach { error("The front activity must not launch this pick") }
        other.focus()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
        assertEquals(listOf(Launcher.Backup), launches)
        owner.detach(launch)
        owner.attach { error("Recreation must not relaunch the picker") }
        other.deliver(Launcher.Backup, URI("content://provider/other"))
        owner.deliver(Launcher.Archive, URI("content://provider/chapter"))
        owner.deliver(Launcher.Backup, URI("content://provider/chosen"))
        val picked = assertNotNull(withTimeout(5_000) { waiting.await() })
        assertEquals("/chosen", picked.read { stream, _ -> stream.bufferedReader().readText() })
    }

    @Test
    fun onlyContentUrisCanBecomeTemporaryDocuments() = runBlocking {
        owner.attach(launch)
        for (uri in listOf("file:///private", "https://example.invalid/backup", "relative")) {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
            owner.deliver(Launcher.Backup, URI(uri))
            assertNull(withTimeout(5_000) { waiting.await() })
        }
    }

    @Test
    fun cancellationAndActivityFinishDiscardOutstandingResults() = runBlocking {
        owner.attach(launch)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
        cancelled.cancelAndJoin()
        val next = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
        assertEquals(listOf(Launcher.Backup), launches)
        owner.deliver(Launcher.Backup, URI("content://provider/late"))
        assertEquals(listOf(Launcher.Backup, Launcher.Backup), launches)
        owner.deliver(Launcher.Backup, null)
        assertNull(withTimeout(5_000) { next.await() })

        val last = async(start = CoroutineStart.UNDISPATCHED) { files.pick() }
        owner.retire()
        owner.deliver(Launcher.Backup, URI("content://provider/finished"))
        assertNull(withTimeout(5_000) { last.await() })
        assertNull(withTimeout(5_000) { files.pick() })
        assertEquals(listOf(Launcher.Backup, Launcher.Backup, Launcher.Backup), launches)
    }
}
