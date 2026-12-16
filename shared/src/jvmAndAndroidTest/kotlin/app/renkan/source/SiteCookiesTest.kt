package app.renkan.source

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
    fun storedCookiesReadBackTheSame() {
        for (stored in listOf(cookies, SiteCookies.None)) assertEquals(stored, SiteCookies.decode(stored.encode()))
        val renewed = cookies.changed(site, "session", "a b,\"c\"=")
        assertEquals(renewed, SiteCookies.decode(renewed.encode()))
    }

    @Test
    fun textThatIsNotStoredCookiesIsNotASignIn() {
        for (text in listOf("", "an API key", "{}", cookies.encode().dropLast(1), cookies.encode().replace("https://manga.example", "http://manga.example"))) assertNull(SiteCookies.decode(text), text)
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
