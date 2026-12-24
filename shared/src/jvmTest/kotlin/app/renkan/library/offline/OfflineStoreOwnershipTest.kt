package app.renkan.library.offline

import app.renkan.library.storage.runChild
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

/** One process owns a store, also after another store in it was refused. */
class OfflineStoreOwnershipTest {
    private val directory: Path = Files.createTempDirectory("renkan-offline-owner")
    private val root = directory.resolve("offline")

    @AfterTest
    fun deleteFiles() {
        directory.toFile().deleteRecursively()
    }

    private fun otherProcess(): String = runChild(OwnershipProbe::class.java, directory, listOf(root.toString())).single()

    @Test
    fun aRefusedOpenInTheOwningProcessKeepsOtherProcessesOut(): Unit = runBlocking {
        OfflineStore.open(root, FakeOfflineRows(emptyList())).use {
            assertEquals(OwnershipProbe.BUSY, otherProcess())
            assertFailsWith<OfflineStoreBusyException> { OfflineStore.open(root, FakeOfflineRows(emptyList())) }
            assertFailsWith<OfflineStoreBusyException> { OfflineStore.open(directory.resolve("offline/../offline"), FakeOfflineRows(emptyList())) }
            assertEquals(OwnershipProbe.BUSY, otherProcess())
        }
        assertEquals(OwnershipProbe.OPENED, otherProcess())
    }
}

/** Tries to open the store at its argument in a separate JVM, and prints whether it could. */
object OwnershipProbe {
    const val BUSY = "busy"
    const val OPENED = "opened"

    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        try {
            OfflineStore.open(Path(args.single()), FakeOfflineRows(emptyList())).close()
            println(OPENED)
        } catch (_: OfflineStoreBusyException) {
            println(BUSY)
        }
    }
}
