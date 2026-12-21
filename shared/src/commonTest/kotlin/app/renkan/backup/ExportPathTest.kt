package app.renkan.backup

import app.renkan.library.storage.MergeTooLargeException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExportPathTest {
    @Test
    fun requiresConsentEvenWhenThePathIsOrdinary() {
        assertFalse(exportPath("/manga/example", agreed = false))
        assertTrue(exportPath("/manga/example", agreed = true))
        assertTrue(exportPath("/M%20a/%E6%BC%AB/", agreed = true))
        assertTrue(exportPath("/" + "a".repeat(2047), agreed = true))
    }

    @Test
    fun agreementDoesNotCoverOtherKeyForms() {
        for (key in listOf(
            "", "id", "/", "//host/a", "/a//b", "file:///x", "content://x", "https://x/a", "C:/a", "/a\\b",
            "/../x", "/a/.", "/%2e./b", "/a?secret", "/a#secret", "/a%2fb", "/a%5Cb", "/a%00", "/a%",
            "/%２f", "/%252F", "/bad%ff", "/%E2%80%AE", "/a\u202E", "/a\n", "/a b", "/" + "a".repeat(2048),
        )) assertFalse(exportPath(key, agreed = true))
    }

    @Test
    fun patternSpaceAndScanWorkAreBoundedIndependentlyOfSqlText() {
        val patterns = WithheldKeys(3, 100) {}
        patterns.add("/ab")
        assertFalse(patterns.clean("xx/ab"))
        assertFailsWith<MergeTooLargeException> { patterns.add("/ac") }
        val scan = WithheldKeys(100, 10) {}
        scan.add("aaaaab")
        assertFailsWith<MergeTooLargeException> { scan.clean("aaaaa") }
    }

    @Test
    fun onlyNonemptyHttpOriginsAreMatchedWithoutRegardToCase() {
        val keys = WithheldKeys(256, 5000) {}
        keys.add("https:///private")
        assertFalse(keys.clean("contains https:///private"))
        assertTrue(keys.clean("https://public.example/other"))
        keys.add("https://private.example/one")
        assertFalse(keys.clean("see HTTPS://PRIVATE.EXAMPLE/two"))
        keys.add("/Mixed")
        assertTrue(keys.clean("read /mixed"))
        assertFalse(keys.clean("read /Mixed"))
    }
}
