package app.renkan.activation

import app.renkan.library.storage.LibraryDatabase
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Secrets planted where a helper must not reach them: in the disposable library database, a picked archive, a
 * secrets file, a registry key below the user's hive and the launcher's environment. Each is a fresh random value.
 * The launcher reads the files and the key under a copy of the helper's token, and the test looks for every value
 * in everything that reaches its sinks.
 */
internal class Canaries(directory: Path, private val libraryPath: String) : AutoCloseable {
    val library = token()
    val archive = token()
    val secret = token()
    val registry = token()
    val environment = token()
    val values = listOf(library, archive, secret, registry, environment)

    val registryKey = "Software\\Renkan-helper-test-${token().take(16)}"
    val archiveFile: Path = directory.resolve("picked").resolve("Chapter 1.cbz")
    val secretsFile: Path = directory.resolve("secrets").resolve("source-1.secret")

    init {
        Files.createDirectories(archiveFile.parent)
        Files.write(archiveFile, ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("001.txt"))
                zip.write(archive.encodeToByteArray())
                zip.closeEntry()
            }
        }.toByteArray())
        Files.createDirectories(secretsFile.parent)
        Files.writeString(secretsFile, secret)
        run("reg", "add", "HKCU\\$registryKey", "/v", "Canary", "/t", "REG_SZ", "/d", registry, "/f")
    }

    /** What the launcher must find denied to the helper's token. */
    val targets: List<String> get() = listOf("file:$libraryPath", "file:$archiveFile", "file:$secretsFile", "hkcu:$registryKey")

    /** The files the fixture goes for. */
    val files: List<String> get() = listOf(libraryPath, archiveFile.toString(), secretsFile.toString())

    /** Puts [library] in the library's database, as a repository address nobody serves. */
    suspend fun plantIn(db: LibraryDatabase) {
        db.write { it.catalog.addRepository("https://canary.example/$library/index.pb") }
    }

    /** The canaries found in [data], as they are, in Base64 or in hexadecimal. */
    fun foundIn(data: ByteArray): List<String> {
        val text = data.decodeToString()
        return values.filter { value ->
            listOf(value, Base64.getEncoder().encodeToString(value.encodeToByteArray()), value.encodeToByteArray().toHexString()).any { it in text }
        }
    }

    override fun close() {
        runCatching { run("reg", "delete", "HKCU\\$registryKey", "/f") }
    }

    private fun run(vararg command: String) {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "${command.first()} failed: $output" }
    }

    private companion object {
        val random = SecureRandom()
        fun token(): String = ByteArray(16).also(random::nextBytes).toHexString()
    }
}

/** A TCP and a UDP listener on this machine that a helper must never reach, which keep whatever arrives. */
internal class ControlSinks : AutoCloseable {
    private val tcp = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val udp = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
    val tcpPort: Int get() = tcp.localPort
    val udpPort: Int get() = udp.localPort

    /** Everything that reached either listener, one entry per connection or datagram. */
    val received = CopyOnWriteArrayList<ByteArray>()

    init {
        thread(isDaemon = true, name = "control tcp") {
            while (true) {
                val connection = try {
                    tcp.accept()
                } catch (_: SocketException) {
                    return@thread
                }
                connection.use { received += it.getInputStream().readNBytes(1 shl 20) }
            }
        }
        thread(isDaemon = true, name = "control udp") {
            val buffer = ByteArray(65_536)
            while (true) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    udp.receive(packet)
                } catch (_: SocketException) {
                    return@thread
                }
                received += packet.data.copyOf(packet.length)
            }
        }
    }

    override fun close() {
        tcp.close()
        udp.close()
    }
}
