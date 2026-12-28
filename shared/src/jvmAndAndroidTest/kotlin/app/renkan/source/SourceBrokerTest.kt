package app.renkan.source

import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal class SourceBrokerTest : SourceNetworkFixture() {
    /** What the broker answers when it is asked without the extension's client, which refuses some requests itself. */
    private fun ask(broker: SourceBroker, url: String, vararg headers: Pair<String, String>): InputStream {
        val out = java.io.ByteArrayOutputStream()
        broker.Exchange(FetchRequest("GET", url, headers.toList(), null)).run(out)
        return FramedInput(out.toByteArray().inputStream())
    }

    @Test
    fun pathThatAServerCouldReadAsOneOutsideTheBaseIsRefused() {
        val broker = broker("$address/base")
        for (path in listOf("%2f..%2fx", "a%2Fb", "..%5cx", "%2e%2e/x", "%2E./x", "..;/x", "..;a=b/x", ".;/x", "..%3bx/x", "..%3B/x", "a/..%3b/..%3Ba=b/x", ".%3b/x", "..%20/x", "%c0%ae%c0%ae/x", "a%c0%afb", "%0a../x", "%ff/x", "%252e%252e/x", "a%00", "..\\x", "a/%2e%2e%2f%2e%2e/x")) {
            val failure = assertFailsWith<SourceFailure>(path) { ask(broker, "$address/base/$path").readBytes() }
            assertEquals(SourceProblem.AddressRefused, failure.problem, path)
        }
        assertTrue(seen.isEmpty(), seen.joinToString { it.path })
        ask(broker, "$address/base/a%20b;v=1/%E6%BC%AB/c..d/.e?f=%2F..%2F").readBytes()
        assertEquals("/base/a%20b;v=1/%E6%BC%AB/c..d/.e?f=%2F..%2F", seen.single().path)
    }

    @Test
    fun baseIsComparedAsItIsSent() {
        val broker = broker("$address/a;b/%61")
        for (path in listOf("/a%3Bb/%61/x", "/a;b/a/x", "/a/%61/x")) {
            assertEquals(SourceProblem.AddressRefused, assertFailsWith<SourceFailure>(path) { ask(broker, address + path).readBytes() }.problem)
        }
        ask(broker, "$address/a;b/%61/x").readBytes()
        assertEquals("/a;b/%61/x", seen.single().path)
    }

    @Test
    fun headerNameThatAServerCouldReadAsAnotherOneIsRefused() {
        for (name in listOf("X-API-Key: mine\r\nX", "X-API-Key:", "Cookie: a=b; c", "Transfer-Encoding ", " Host", "", "X-Ü")) {
            assertFailsWith<SourceFailure>(name) { ask(broker(), "$address/", name to "value").readBytes() }
        }
        assertTrue(seen.isEmpty())
    }

    @Test
    fun answersHeaderNameThatRepeatsTheKeyIsLeftOut() {
        respondWithKey()
        ask(broker(secret = "the-real-key"), address + "/").use { answer ->
            val head = FetchHead.read(answer.readBytes())!!
            assertEquals(emptyList(), head.headers.filter { (name, _) -> name.startsWith("X-the", ignoreCase = true) })
        }
    }
}
