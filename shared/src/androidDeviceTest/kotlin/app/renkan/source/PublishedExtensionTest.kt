package app.renkan.source

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.activation.AndroidPackageInspector
import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.storage.SourceServer
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Replays the published Komga extension against a server on this device's loopback address. Without
 * the arguments that [docs/building.md] names it checks nothing.
 */
class PublishedExtensionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val given = InstrumentationRegistry.getArguments()

    private fun argument(name: String): String? = given.getString("renkan.$name")

    @Test
    fun komgaListsSearchesAndReadsThroughRenkan(): Unit = runBlocking {
        val extension = argument("komga") ?: return@runBlocking
        val address = assertNotNull(argument("komgaServer"))
        val expected = assertNotNull(argument("komgaPages")).split(',')
        val file = File(context.cacheDir, "komga.apk").also { File(extension).copyTo(it, overwrite = true) }
        val code = PackageCode(file.toPath(), assertNotNull(AndroidPackageInspector(context.packageManager).inspect(file.toPath())).entryClasses)
        val ids = listOf(4508733312114627536, 8074481155021144106)
        val keys = assertNotNull(argument("komgaKeys")).split(',')
        assertEquals(ids.size, keys.size)
        assertEquals(ids.size, keys.filter { it.isNotBlank() }.toSet().size, "Each source needs a key of its own.")
        val sources = IsolatedSources(context, allowLoopbackHttp = true)

        fun start(id: Long, key: String) = ServerSignIn.Komga.let {
            SourceStart(code, SourceId(id), it.settings(address), SourceAccess.Server(SourceServer.parse(address)!!, it.header, key))
        }
        for ((id, key) in ids.zip(keys)) {
            val source = sources.start(start(id, key))
            try {
                val popular = source.titles(SourceQuery.Popular, 1)
                val title = popular.titles.single()
                assertEquals(false, popular.hasMore)
                assertEquals(listOf(title), source.titles(SourceQuery.Search("Standard"), 1).titles)
                assertEquals(listOf(title), source.titles(SourceQuery.Latest, 1).titles)
                assertEquals(emptyList(), source.titles(SourceQuery.Search("nothing has this name"), 1).titles)
                val status = SourceFilter.Group("Status", listOf("Ongoing", "Ended", "Abandoned", "Hiatus").map { SourceFilter.Toggle(it, on = false) })
                val abilities = source.abilities()
                assertTrue(abilities.latest)
                assertTrue(status in abilities.filters, "${abilities.filters}")
                suspend fun having(state: String) =
                    source.titles(SourceQuery.Search("", listOf(FilterChoice(listOf(FilterStep("Status"), FilterStep(state)), FilterValue.Toggle(true)))), 1).titles
                assertEquals(listOf(title), having("Ongoing"))
                assertEquals(emptyList(), having("Ended"))
                assertEquals(SourceProblem.FiltersChanged, assertFailsWith<SourceFailure> { having("Lost") }.problem)
                val cover = withContext(Dispatchers.IO) { source.cover(assertNotNull(title.cover)).bytes.use { it.readBytes() } }
                assertNotNull(BitmapFactory.decodeByteArray(cover, 0, cover.size))
                assertEquals(SourceProblem.AddressRefused, assertFailsWith<SourceFailure> { source.cover("https://elsewhere.example/1.jpg") }.problem)
                val listed = source.chapters(title)
                assertEquals(title.cover, listed.details.cover)
                assertEquals(TitleStatus.Ongoing, listed.details.status)
                assertEquals(5, listed.chapters.size)
                val read = listed.chapters.flatMap { chapter -> source.pages(chapter) }.map { page ->
                    withContext(Dispatchers.IO) { source.image(page).bytes.use { sha256(it.readBytes()) } }
                }
                assertEquals(expected, read)
            } finally {
                source.end()
            }
        }
        val refused = sources.start(start(ids.first(), "not a key"))
        try {
            val failure = assertFailsWith<SourceFailure> { refused.titles(SourceQuery.Popular, 1) }
            assertEquals(SourceProblem.SignInNeeded, failure.problem)
        } finally {
            refused.end()
        }
        assertTrue(file.delete())
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
