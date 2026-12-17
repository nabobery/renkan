package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class RemoteIdentityTest {

    @Test
    fun equalServersHaveOneAddress() {
        val expected = mapOf(
            "https://Library.Example" to "https://library.example",
            "HTTPS://library.example:443/" to "https://library.example",
            "https://library.example./" to "https://library.example",
            "http://library.example:80/Komga//" to "http://library.example/Komga",
            "http://192.0.2.7:25600" to "http://192.0.2.7:25600",
            "http://nas_1:08080" to "http://nas_1:8080",
            "http://[2001:DB8::1]:25600/a" to "http://[2001:db8::1]:25600/a",
            "http://[::]" to "http://[::]",
            "http://[1:2:3:4:5:6:7:8]" to "http://[1:2:3:4:5:6:7:8]",
            "http://[::ffff:192.0.2.7]" to "http://[::ffff:192.0.2.7]",
            "http://[1:2:3:4:5:6:192.0.2.7]" to "http://[1:2:3:4:5:6:192.0.2.7]",
        )
        for ((text, address) in expected) assertEquals(address, SourceServer.parse(text)?.address, text)
    }

    @Test
    fun serversThatMayDifferStayDifferent() {
        val servers = listOf(
            "https://library.example", "http://library.example", "https://library.example:8443", "https://library.example/a",
            "https://library.example/A", "https://library.example/%61", "https://library.example/%E6%BC%AB%e7%94%bb", "https://library.example/a%20b", "https://www.library.example",
            "https://library.example/~a/b-c_d.e!$&'()*+,;=:f",
        )
        assertEquals(servers.size, servers.map { checkNotNull(SourceServer.parse(it)) }.toSet().size)
    }

    @Test
    fun serverNeverHoldsACredentialOrAnAmbiguousAddress() {
        val refused = listOf(
            "", "library.example", "ftp://library.example", "https://", "https:///a", "https://reader:secret@library.example",
            "https://reader@library.example", "https://library.example?token=1", "https://library.example/a?token=1",
            "https://library.example#token", "https://library.example:0", "https://library.example:65536", "https://library.example:000443", "https://library.example:",
            "https://library.example:+80", "https://library.example/a/../b", "https://library.example/.", "https://library.example\\@evil.example",
            "https://library .example", " https://library.example", "https://library.example\n", "https://bücher.example", "https://a..example",
            "https://.", "https://[::1", "https://[]", "https://[::1]x", "https://[zz::1]", "https://library.example/" + "a".repeat(2048),
            "https://library.example/%zz", "https://library.example/a%2", "http://[1:2]", "http://[1::2::3]", "http://[1:2:3:4:5:6:7:8:9]",
            "http://[12345::1]", "http://[:1:2:3:4:5:6:7]", "http://[::1:]", "http://[::1.2.3]", "http://[::1.2.3.256]", "http://[1.2.3.4::]",
            "http://[1::2:3:4:5:6:7:8]", "http://[::ffff:192.0.2.007]", "https://library.example/a[b]", "https://library.example/a|b",
            "https://library.example/<a>", "https://library.example/a%2Fb", "https://library.example/a%5cb", "https://library.example/%2e%2E/a",
            "https://library.example/a%252fb", "https://library.example/a%00", "https://library.example/a/..;x/b", "https://library.example/.;/b", "https://library.example/a/..%3Bx/b", "https://library.example/a/.%3b/b",
            "https://library.example/%c0%ae%c0%ae/b", "https://library.example/a%C0%AFb", "https://library.example/%e0%80%ae/b", "https://library.example/%0a../b",
            "https://" + "a".repeat(64) + ".example", "https://" + "a.".repeat(126) + "ab",
            "https://library.example/a%7F", "https://library.example/%ff", "https://library.example/%ed%a0%80", "https://library.example/%c3",
        )
        for (text in refused) assertEquals(null, SourceServer.parse(text), text)
    }

    @Test
    fun configurationsDifferByEveryPart() {
        val server = SourceServer.parse("https://library.example")
        val base = SourceConfiguration("app.example", SourceId(9_007_199_254_740_993), server)

        assertNotEquals(base, base.copy(packageName = "app.Example"))
        assertNotEquals(base, base.copy(sourceId = SourceId(9_007_199_254_740_992)))
        assertNotEquals(base, base.copy(server = null))
        assertNotEquals(base, base.copy(profile = SourceProfileId.random()))
        assertNotEquals(SourceProfileId.random(), SourceProfileId.random())
    }

    @Test
    fun reservedAndBlankIdentitiesAreRefused() {
        assertFailsWith<IllegalArgumentException> { SourceConfiguration("app.example", SourceId(0)) }
        assertFailsWith<IllegalArgumentException> { SourceConfiguration(" ", SourceId(1)) }
        assertFailsWith<IllegalArgumentException> { SourceProfileId("") }
        assertFailsWith<IllegalArgumentException> { SourceLabels(name = " ") }
        assertFailsWith<IllegalArgumentException> { SourceLabels(profileName = "") }
    }

    @Test
    fun listingRefusesMissingAndRepeatedKeysAndKeepsRepeatedNumbers() {
        val a = RemoteChapterListing("a", "Ch. 42", "42", "A")
        assertEquals(2, RemoteEditionListing("s", "Series", listOf(a, a.copy(key = "b"))).chapters.size)
        val repeated = assertFailsWith<RepeatedChapterKeyException> { RemoteEditionListing("s", "Series", listOf(a, a.copy(number = "43"))) }
        assertEquals("a", repeated.key)
        assertFailsWith<IllegalArgumentException> { RemoteEditionListing(" ", "Series", listOf(a)) }
        assertFailsWith<IllegalArgumentException> { RemoteEditionListing("s", "", listOf(a)) }
        assertFailsWith<IllegalArgumentException> { RemoteEditionListing("s", "Series", listOf(a), editionKey = "") }
        assertFailsWith<IllegalArgumentException> { RemoteChapterListing("") }
        assertFailsWith<IllegalArgumentException> { RemoteChapterListing("a", name = " ") }
    }

    @Test
    fun identitiesRefuseTextThatADatabaseDriverReadsBackAsAnother() {
        val high = Char(0xD83D)
        val low = Char(0xDE00)
        for (altered in listOf("a${Char(0)}b", "a$high", "${high}b", "a$low", "$low$high", "$high$high$low")) {
            assertFailsWith<IllegalArgumentException> { RemoteChapterListing(altered) }
            assertFailsWith<IllegalArgumentException> { RemoteEditionListing(altered, "Series", emptyList()) }
            assertFailsWith<IllegalArgumentException> { RemoteEditionListing("/series", "Series", emptyList(), editionKey = altered) }
            assertFailsWith<IllegalArgumentException> { SourceConfiguration(altered, SourceId(1)) }
            assertFailsWith<IllegalArgumentException> { SourceProfileId(altered) }
        }
        assertEquals("a$high$low", RemoteChapterListing("a$high$low").key)
    }

    @Test
    fun sourceLabelsRefuseTheNulCharacterThatWouldReadBackAsNoName() {
        val cut = "${Char(0)}Komga"
        assertFailsWith<IllegalArgumentException> { SourceLabels(name = cut) }
        assertFailsWith<IllegalArgumentException> { SourceLabels(language = cut) }
        assertFailsWith<IllegalArgumentException> { SourceLabels(profileName = cut) }
    }

    @Test
    fun sourceWithoutANameShowsItsExactId() {
        fun source(labels: SourceLabels) = SourceInstance(
            SourceInstanceId("i"), SourceConfiguration("app.example", SourceId(Long.MIN_VALUE)), null, "https://one.example/index.pb",
            Sha256("ab".repeat(32)), labels, enabled = true, connection = 1,
        )

        assertEquals("-9223372036854775808", source(SourceLabels()).displayName)
        assertEquals("Komga", source(SourceLabels("Komga")).displayName)
    }

    @Test
    fun sourcesOfOneWebsiteAreToldApartByLanguageAndThoseOnAServerAreNot() {
        fun name(labels: SourceLabels, server: SourceServer? = null) = SourceInstance(
            SourceInstanceId("i"), SourceConfiguration("app.example", SourceId(7), server), null, "https://one.example/index.pb",
            Sha256("ab".repeat(32)), labels, enabled = true, connection = 1,
        ).displayName

        assertEquals("Comics (en)", name(SourceLabels("Comics", "en")))
        assertEquals("Comics (es)", name(SourceLabels("Comics", "es")))
        assertEquals("7 (en)", name(SourceLabels(language = "en")))
        assertEquals("Komga", name(SourceLabels("Komga", "all"), SourceServer.parse("https://komga.example")))
    }
}
