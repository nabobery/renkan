package app.renkan.source

import app.renkan.library.storage.AccountToken
import app.renkan.library.storage.SiteOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SiteCookiesTest {
    private val site = SiteOrigin.of("https://manga.example")!!
    private val images = SiteOrigin.of("https://img.manga.example")!!
    private val cookies = SiteCookies.signedIn(mapOf(site to "session=one; theme=dark=2", images to null))

    @Test
    fun cookiesGoOnlyToTheOriginTheyWereReadFrom() {
        assertEquals("session=one; theme=dark=2", cookies.header(site))
        assertNull(cookies.header(images))
        assertNull(cookies.header(SiteOrigin.of("https://manga.example:8443")!!))
    }

    @Test
    fun answerMayRenewOrRemoveACookieOfTheSignInAndNeverAddOne() {
        assertEquals("session=two; theme=dark=2", cookies.changed(site, "session", "two").header(site))
        assertEquals("theme=dark=2", cookies.changed(site, "session", null).header(site))
        assertEquals(cookies, cookies.changed(site, "cleared", "yes"))
        assertEquals(cookies, cookies.changed(images, "session", "two"))
    }

    @Test
    fun removedCookieIsNotBroughtBackByALaterAnswer() {
        val without = cookies.changed(site, "session", null)
        assertEquals(without, without.changed(site, "session", "again"))
        assertTrue(without.changed(site, "theme", null).isEmpty)
    }

    @Test
    fun storedCookiesReadBackTheSameWithTheirAccount() {
        val token = AccountToken.random()
        for (stored in listOf(cookies, SiteCookies.None)) assertEquals(SiteCookies.Stored(stored, token), SiteCookies.decodeStored(stored.encode(token)))
        val renewed = cookies.changed(site, "session", "a b,\"c\"=")
        assertEquals(SiteCookies.Stored(renewed, AccountToken.Legacy), SiteCookies.decodeStored(renewed.encode(AccountToken.Legacy)))
        assertEquals(renewed, SiteCookies.decode(renewed.encode(token)))
    }

    @Test
    fun cookiesStoredBeforeAccountsHadTokensAreTheLegacyAccount() {
        val earlier = "site cookies 1\nhttps://manga.example\tsession\tone\nhttps://manga.example\ttheme\tdark=2\nend"
        assertEquals(SiteCookies.Stored(cookies, AccountToken.Legacy), SiteCookies.decodeStored(earlier))
        assertEquals(SiteCookies.Stored(SiteCookies.None, AccountToken.Legacy), SiteCookies.decodeStored("site cookies 1\nend"))
    }

    @Test
    fun textThatIsNotStoredCookiesIsNotASignIn() {
        val token = AccountToken.random()
        val stored = cookies.encode(token)
        for (
            text in listOf(
                "", "an API key", "{}", stored.dropLast(1), stored.replace("https://manga.example", "http://manga.example"),
                stored.replace(token.value, token.value.uppercase()), stored.replace(token.value, "unknown2"), stored.replace("${token.value}\n", ""),
                stored.replace("site cookies 2", "site cookies 3"),
            )
        ) {
            assertNull(SiteCookies.decodeStored(text), text)
            assertNull(SiteCookies.decode(text), text)
        }
    }

    @Test
    fun cookiesNeverCarryAnAccountTheyCannotHave() {
        val token = AccountToken.random()
        val stored = cookies.encode(token)
        for (text in listOf(stored.replace(token.value, "unknown"), stored.replace(token.value, "none"), "site cookies 2\nunknown\nend", "site cookies 2", "site cookies 2\n", "site cookies 2\r\n${token.value}\nend")) {
            assertNull(SiteCookies.decodeStored(text), text)
        }
        assertEquals(SiteCookies.Stored(SiteCookies.None, AccountToken.None), SiteCookies.decodeStored("site cookies 2\nnone\nend"))
    }

    @Test
    fun nothingTooLargeOrMalformedIsKept() {
        assertTrue(SiteCookies.signedIn(mapOf(site to null)).isEmpty)
        assertTrue(SiteCookies.signedIn(mapOf(site to "a=1\r\nX-Other: 2")).isEmpty)
        assertTrue(SiteCookies.signedIn(mapOf(site to "a=${"x".repeat(SiteCookies.MAX_CHARS)}")).isEmpty)
        assertEquals(cookies, cookies.changed(site, "session", "x".repeat(SiteCookies.MAX_CHARS)))
        assertEquals(cookies, cookies.changed(site, "session", "a\nb"))
    }

    @Test
    fun textOfCookiesNamesNoValue() = assertFalse("one" in cookies.toString())
}
