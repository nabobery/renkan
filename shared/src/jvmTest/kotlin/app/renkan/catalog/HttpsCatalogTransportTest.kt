package app.renkan.catalog

import app.renkan.library.storage.RefreshProblem
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.io.path.deleteExisting
import kotlin.io.path.inputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Fetches over TLS from a server on this machine, whose certificate is made for each test. */
class HttpsCatalogTransportTest {

    private val folder: Path = Files.createTempDirectory("renkan-tls")
    private val store = folder.resolve("server.p12")
    private val password = "fixture".toCharArray()

    private val context: SSLContext by lazy {
        val keytool = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "server", "-keyalg", "EC",
            "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", String(password),
        ).redirectErrorStream(true).redirectOutput(folder.resolve("keytool.txt").toFile()).start()
        assertTrue(keytool.waitFor(60, TimeUnit.SECONDS) && keytool.exitValue() == 0)
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password) } }
        val own = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        SSLContext.getInstance("TLS").apply { init(own.keyManagers, trusted.trustManagers, null) }
    }

    @AfterTest
    fun deleteCertificate() = Files.list(folder).use { files -> files.forEach { it.deleteExisting() } }.also { folder.deleteExisting() }

    /** Answers each connection with the next of [answers], then with the last one, as far as the client reads them. */
    private fun serving(vararg answers: ByteArray, client: (CatalogAddress) -> Unit) {
        (context.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { listener ->
            thread(isDaemon = true) {
                var served = 0
                while (!listener.isClosed) {
                    runCatching {
                        listener.accept().use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            while (!input.readLine().isNullOrEmpty()) Unit
                            socket.getOutputStream().run {
                                write(answers[minOf(served++, answers.lastIndex)])
                                flush()
                            }
                        }
                    }
                }
            }
            client(assertNotNull(CatalogAddress.parse("https://localhost:${listener.localPort}/index.pb", allowLoopbackHttp = false)))
        }
    }

    private fun answer(headers: String, body: ByteArray) = "HTTP/1.1 200 OK\r\n$headers\r\n\r\n".encodeToByteArray() + body

    private fun get(address: CatalogAddress, transport: HttpCatalogTransport = HttpCatalogTransport(sockets = context.socketFactory)) =
        runBlocking { transport.get(address, CatalogLimits().maxCompressedBytes, publicOnly = false) }

    private fun problem(address: CatalogAddress) = assertFailsWith<CatalogFetchException> { get(address) }.problem

    private val small = answer("Content-Length: 2", ByteArray(2))

    @Test
    fun aCatalogOfTheGreatestSizeArrivesOverTls() {
        val published = ByteArray(CatalogLimits().maxCompressedBytes) { it.toByte() }
        serving(answer("Content-Length: ${published.size}", published)) { address ->
            assertContentEquals(published, assertIs<CatalogResponse.Body>(get(address)).bytes)
        }
    }

    @Test
    fun aCatalogInTinyChunksArrivesWhole() {
        val published = ByteArray(200_000) { it.toByte() }
        val chunks = ByteArrayOutputStream()
        published.forEach { chunks.write("1\r\n".encodeToByteArray() + it + "\r\n".encodeToByteArray()) }
        chunks.write("0\r\n\r\n".encodeToByteArray())
        serving(answer("Transfer-Encoding: chunked", chunks.toByteArray())) { address ->
            assertContentEquals(published, assertIs<CatalogResponse.Body>(get(address)).bytes)
        }
    }

    @Test
    fun headersAndTrailersAreBoundedBeforeThePlatformKeepsThem() {
        val long = "X-Long: " + "a".repeat(200_000)
        val many = (1..20_000).joinToString("\r\n") { "X$it: a" }
        for (fields in listOf(long, many)) {
            serving(answer("$fields\r\nContent-Length: 2", ByteArray(2))) { assertEquals(RefreshProblem.TooLarge, problem(it)) }
            serving(answer("Transfer-Encoding: chunked", "1\r\na\r\n0\r\n$fields\r\n\r\n".encodeToByteArray())) { assertEquals(RefreshProblem.TooLarge, problem(it)) }
        }
    }

    @Test
    fun anotherTryByThePlatformDoesNotHideOversizedHeaders() =
        serving(answer("X-Long: " + "a".repeat(200_000), ByteArray(0)), small) { assertEquals(RefreshProblem.TooLarge, problem(it)) }

    @Test
    fun aRedirectWithOversizedHeadersIsNotFollowed() {
        val redirect = "HTTP/1.1 302 Found\r\nLocation: /elsewhere\r\nX-Long: ${"a".repeat(200_000)}\r\n\r\n".encodeToByteArray()
        serving(redirect) { assertEquals(RefreshProblem.TooLarge, problem(it)) }
    }

    @Test
    fun headersJustWithinTheBoundDoNotDependOnHowTheBodyFollows() {
        val published = ByteArray(100_000) { it.toByte() }
        // The client reads on into the body while it looks for the end of the headers.
        serving(answer("X-Long: ${"a".repeat(130_900)}\r\nContent-Length: ${published.size}", published)) { address ->
            assertContentEquals(published, assertIs<CatalogResponse.Body>(get(address)).bytes)
        }
    }

    @Test
    fun anUntrustedCertificateIsRefused() = serving(small) { address ->
        val failure = assertFailsWith<CatalogFetchException> { get(address, HttpCatalogTransport()) }
        assertEquals(RefreshProblem.InsecureConnection, failure.problem)
        assertIs<SSLException>(failure.cause)
    }
}
