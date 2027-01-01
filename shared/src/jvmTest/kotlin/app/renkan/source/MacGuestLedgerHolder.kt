package app.renkan.source

import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.io.path.Path

/** Holds the guest ledger's lock at the path it is given, as another Renkan process would, until its input ends. */
object MacGuestLedgerHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(Path(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                println("locked")
                System.out.flush()
                while (System.`in`.read() >= 0) continue
            }
        }
    }
}
