package app.renkan.source

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TitleLinkTest {
    private fun key(link: String, address: String = "https://library.example/komga") = ServerSignIn.Komga.titleKey(address, link)

    @Test
    fun linkToASeriesNamesItsKeyWhateverFollows() {
        val key = "https://library.example/komga/api/v1/series/0SHTS6JFVH0DA"
        for (link in listOf("", "/", "?page=2", "#books", "/?a=b#c").map { "https://library.example/komga/series/0SHTS6JFVH0DA$it" }) assertEquals(key, key(link))
        assertEquals(key, key("HTTPS://Library.Example:443/komga/series/0SHTS6JFVH0DA"))
        assertEquals("http://127.0.0.1:25600/api/v1/series/A1", key("http://127.0.0.1:25600/series/A1", "http://127.0.0.1:25600"))
    }

    @Test
    fun linkElsewhereOrToSomethingElseNamesNone() {
        for (link in listOf(
            "https://library.example/series/A1", "https://library.example/komga/book/A1", "https://library.example/komga/series/",
            "https://library.example/komga/series/A1/books", "https://library.example/komga/series/..", "https://library.example/komga/series/%41",
            "https://library.example.evil.example/komga/series/A1", "https://user:key@library.example/komga/series/A1", "http://library.example/komga/series/A1",
            "https://library.example:8443/komga/series/A1", "https://library.example/komgab/series/A1", "komga/series/A1",
        )) assertNull(key(link), link)
    }

    @Test
    fun linkIsFoundInSharedText() {
        assertEquals("https://a.example/series/1", linkIn("Read this:\nhttps://a.example/series/1 now"))
        assertEquals("HTTP://a.example", linkIn("HTTP://a.example"))
        for (shared in listOf("See (%s)", "<%s>", "“%s”", "‘%s’", "\"%s\",", "[Title](%s).", "Title: %s!", "%s")) {
            assertEquals("https://a.example/series/1", linkIn(shared.replace("%s", "https://a.example/series/1")), shared)
        }
        assertNull(linkIn("xhttps://a.example"))
        assertNull(linkIn("https is safer"))
        assertNull(linkIn("ftp://a.example"))
    }
}
