package app.renkan.source

import app.renkan.activation.ActivePackages
import app.renkan.catalog.SourceId
import app.renkan.library.index.ByteArraySink
import app.renkan.library.index.TestImages
import app.renkan.library.index.sha256
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.RemoteAddResult
import app.renkan.library.storage.SourceConfiguration
import app.renkan.library.storage.SourceInstanceId
import app.renkan.library.storage.SourceLabels
import app.renkan.library.storage.SourceProfileId
import app.renkan.library.storage.SourceServer
import app.renkan.library.storage.libraryTest
import app.renkan.library.storage.withLibrary
import app.renkan.source.SourceFixture.KOMGA
import app.renkan.source.SourceFixture.approveExtension
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class SourceProfileTest {
    private data class Profile(val name: String, val decimalId: String, val address: String)

    private val secrets = FakeSecrets()
    private val profiles = listOf(
        Profile("north", "9007199254740993", "https://north.example"),
        Profile("south", "9007199254740992", "https://south.example"),
        Profile("west", "4508733312114627536", "https://west.example"),
    )

    @Test
    fun eachProfileKeepsItsSourceSettingsAndSeriesAcrossRestart() = libraryTest { path ->
        val (instances, added) = withLibrary(path) { db ->
            val instances = db.write { writer ->
                val ids = profiles.map { SourceId(it.decimalId.toLong()) }
                val origin = writer.approveExtension(sources = ids)
                profiles.associateWith { profile ->
                    val configuration = SourceConfiguration(
                        KOMGA,
                        assertNotNull(SourceId.parse(profile.decimalId)),
                        assertNotNull(SourceServer.parse(profile.address)),
                        SourceProfileId(profile.name),
                    )
                    writer.remote.addSource(configuration, origin, SourceLabels("Komga", "all", profile.name))
                }
            }
            instances.forEach { (profile, instance) -> secrets.kept[instance] = profile.name }
            val added = checkProfiles(db, instances)
            assertEquals(profiles.size, added.values.map { it.seriesId }.toSet().size)
            instances to added
        }
        withLibrary(path) { db -> checkProfiles(db, instances, added) }
    }

    private suspend fun checkProfiles(
        db: LibraryDatabase,
        instances: Map<Profile, SourceInstanceId>,
        saved: Map<Profile, RemoteAddResult> = emptyMap(),
    ): Map<Profile, RemoteAddResult> {
        val runner = FakeRunner { start -> server(start.access.secret) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sessions = SourceSessions(runner, scope)
        val gateway = SourceGateway({ db }, sessions, { ActivePackages { _, _ -> SourceFixture.code() } }, secrets)
        try {
            return instances.mapValues { (profile, instance) ->
                val configuration = db.read { assertNotNull(it.remote.source(instance)).configuration }
                assertEquals(profile.name, configuration.profile.value)
                assertEquals(profile.decimalId, configuration.sourceId.toString())
                assertEquals(profile.address, configuration.server?.address)
                val title = gateway.titles(instance, SourceQuery.Popular, 1).titles.single()
                val start = runner.started.last().start
                assertEquals(profile.decimalId, start.sourceId.toString())
                assertEquals(mapOf("Address" to profile.address, "API key" to ServerSignIn.PLACEHOLDER), start.settings)
                val listing = gateway.chapters(instance, title)
                assertEquals(profile in saved, listing.inLibrary)
                val added = saved[profile] ?: gateway.add(listing, allowSameTitle = true)
                db.read {
                    assertEquals(added.seriesId, it.edition(added.editionId)?.seriesId)
                    val remote = assertNotNull(it.remote.remoteEdition(added.editionId))
                    assertEquals(instance, remote.sourceId)
                    assertEquals("/series/1", remote.seriesKey)
                }
                checkPages(db, gateway, profile, added, profile in saved)
                added
            }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun checkPages(
        db: LibraryDatabase,
        gateway: SourceGateway,
        profile: Profile,
        added: RemoteAddResult,
        reopened: Boolean,
    ) {
        val chapters = db.read { it.remote.remoteChapters(added.editionId) }
        val keys = if (profile.name == "south") listOf("/a", "/z") else listOf("/z", "/a")
        assertEquals(keys, chapters.map { it.key })
        for ((index, chapter) in chapters.withIndex()) {
            val prefix = profile.name + keys[index]
            val expected = listOf("$prefix/back-1", "$prefix/front-0").map { TestImages.png(30, 40, it) }
            val hashes = expected.map(::sha256)
            suspend fun stored() = db.read { it.manifestRevisions(chapter.chapterId).single().pages }
            if (reopened) assertEquals(hashes, stored().map { it.contentSha256 })
            val actual = gateway.open(chapter.chapterId).use { pages ->
                stored().map { page -> ByteArraySink().also { pages.read(page, it) }.bytes() }
            }
            assertEquals(hashes, actual.map(::sha256), prefix)
            assertEquals(sha256(expected[0] + expected[1]), sha256(actual[0] + actual[1]), prefix)
            assertEquals(hashes, stored().map { it.contentSha256 })
        }
    }

    private fun server(name: String) = ScriptedServer().apply {
        titles = { _, _ -> ListedTitles(listOf(ListedTitle("/series/1", "Seed")), hasMore = false) }
        chapters = { title ->
            val listed = listOf(ListedChapter("/z", "Z"), ListedChapter("/a", "A"))
            val answer = ListedChapters(title.title, if (name == "south") listed.reversed() else listed)
            assertNotNull(SourceWire.chapters(SourceWire.write(answer)))
        }
        pages = { chapter ->
            val pages = listOf(SourcePage(1, chapter.key + "/back", null), SourcePage(0, chapter.key + "/front", null))
            assertNotNull(SourceWire.pages(SourceWire.write(pages)))
        }
        image = { page -> TestImages.png(30, 40, "$name${page.url}-${page.index}") }
    }
}
