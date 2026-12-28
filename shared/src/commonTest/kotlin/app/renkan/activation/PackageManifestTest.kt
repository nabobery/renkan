package app.renkan.activation

import app.renkan.catalog.ContentWarning
import app.renkan.catalog.PackageFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PackageManifestTest {

    private val signers = setOf(Sha256("ab".repeat(32)))
    private val digest = Sha256("cd".repeat(32))
    private val sourceClass = "tachiyomi.extension.class" to "app.example.One"

    private fun describe(vararg metadata: Pair<String, Any?>, versionName: String? = "1.4.7", features: Set<String> = setOf("tachiyomi.extension")) =
        PackageManifest("app.example.one", 7, versionName, features, mapOf(*metadata)).describe(signers, digest, PackageFormat.Apk)

    @Test
    fun anExtensionIsDescribedByWhatItDeclares() {
        val described = describe(sourceClass, "tachiyomix.extensionLib" to 1.6f, "tachiyomix.contentWarning" to 1, "tachiyomi.extension.nsfw" to 1)

        assertEquals(InspectedPackage("app.example.one", 7, "1.6", signers, digest, ContentWarning.Mixed, listOf("app.example.One"), format = PackageFormat.Apk), described)
    }

    @Test
    fun aPackageWithoutTheFeatureOrASourceClassIsNotAnExtension() {
        assertNotNull(describe(sourceClass))
        assertNull(describe(sourceClass, features = emptySet()))
        assertNull(describe(sourceClass, features = setOf("android.hardware.camera")))
        for (value in listOf(null, "", " ", " ; ", 5)) assertNull(describe("tachiyomi.extension.class" to value), "$value")
        assertNull(describe("tachiyomi.extension.factory" to "app.example.One"))
    }

    @Test
    fun entryClassesAreNamedInFull() {
        val described = describe("tachiyomi.extension.class" to ".One; other.Two ;.three.Three;")

        assertEquals(listOf("app.example.one.One", "other.Two", "app.example.one.three.Three"), described?.entryClasses)
    }

    @Test
    fun theFullNamesOfTheEntryClassesAreLimitedTogether() {
        fun named(declared: String) = describe("tachiyomi.extension.class" to declared)?.entryClasses?.size
        val limit = 64 * 1024
        assertEquals(1, named("x".repeat(limit)))
        assertNull(named("x".repeat(limit + 1)))
        assertNull(named(";".repeat(limit) + "x"))

        // The package name counts for every class that leaves it out, so 16 characters are declared as 1.
        assertEquals(limit / 16, named(".;".repeat(limit / 16)))
        assertNull(named(".;".repeat(limit / 16 + 1)))
    }

    @Test
    fun theLibraryIsReadExactlyAndOnlyFallsBackToTheVersionNameWhenNotDeclared() {
        fun library(declared: Any?) = describe(sourceClass, "tachiyomix.extensionLib" to declared)?.extensionLibrary
        assertEquals("1.6", library(1.6f))
        assertEquals("1.6", library("1.6"))
        assertEquals("1.60", library("1.60"))
        assertEquals("2", library(2))
        assertNull(library(null))

        fun fromName(name: String?) = describe(sourceClass, versionName = name)?.extensionLibrary
        assertEquals("1.4", fromName("1.4.7"))
        assertEquals("1", fromName("1.4"))
        assertNull(fromName("14"))
        assertNull(fromName(null))
    }

    @Test
    fun theContentWarningUsesThePackagesOwnNumbers() {
        fun warning(vararg metadata: Pair<String, Any?>) = describe(sourceClass, *metadata)?.contentWarning
        val current = "tachiyomix.contentWarning"
        val older = "tachiyomi.extension.nsfw"
        assertEquals(ContentWarning.Safe, warning(current to 0))
        assertEquals(ContentWarning.Mixed, warning(current to 1))
        assertEquals(ContentWarning.Nsfw, warning(current to 2))
        assertEquals(ContentWarning.Unrecognized(3), warning(current to 3))
        assertEquals(ContentWarning.Unrecognized(-1), warning(current to "2"))
        assertEquals(ContentWarning.Safe, warning(older to 0))
        assertEquals(ContentWarning.Nsfw, warning(older to 1))
        assertEquals(ContentWarning.Unrecognized(2), warning(older to 2))
        assertEquals(ContentWarning.Safe, warning(current to 0, older to 1))
        assertEquals(ContentWarning.Unspecified, warning())
    }
}
