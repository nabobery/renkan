package app.renkan.activation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ExtensionLibraryTest {

    private val own = javaClass.classLoader
    private val library = ExtensionLibrary(own, Any::class.java.classLoader)

    @Test
    fun extensionsShareTheLibrariesTheyAreBuiltFor() {
        for (name in listOf("kotlin.Unit", "kotlinx.coroutines.Job", "java.lang.String")) assertSame(own.loadClass(name), library.loadClass(name))
    }

    @Test
    fun extensionsSeeNothingElseOfRenkan() {
        for (name in listOf("app.renkan.activation.ExtensionController", "androidx.sqlite.SQLiteConnection", "org.apache.commons.compress.archivers.zip.ZipFile", "kotlinx.coroutinesfake.Job")) {
            assertFailsWith<ClassNotFoundException>(name) { library.loadClass(name) }
        }
    }

    @Test
    fun onlyNamesOfTheseLibrariesAreLookedForInRenkan() {
        val asked = mutableListOf<String>()
        val recording = object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> {
                asked += name
                throw ClassNotFoundException(name)
            }
        }
        val library = ExtensionLibrary(recording, system = null)
        for (name in listOf("kotlinx.coroutinesfake.Job", "kotlinx.coroutines.Missing", "app.renkan.Missing")) {
            assertFailsWith<ClassNotFoundException>(name) { library.loadClass(name) }
        }
        assertEquals(listOf("kotlinx.coroutines.Missing"), asked)
    }
}
