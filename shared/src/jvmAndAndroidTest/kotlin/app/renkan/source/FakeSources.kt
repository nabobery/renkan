package app.renkan.source

import app.renkan.activation.PackageCode
import app.renkan.catalog.SourceId
import app.renkan.library.index.RemotePageImage
import app.renkan.library.storage.SourceServer
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

/** What a scripted source answers. Every part can be replaced while it runs. */
internal class ScriptedServer {
    @Volatile var titles: suspend (SourceQuery, Int) -> ListedTitles = { _, _ -> ListedTitles(emptyList(), hasMore = false) }
    @Volatile var chapters: suspend (ListedTitle) -> ListedChapters = { ListedChapters(it.title, emptyList()) }
    @Volatile var pages: suspend (ListedChapter) -> List<SourcePage> = { emptyList() }
    @Volatile var image: suspend (SourcePage) -> ByteArray = { ByteArray(0) }

    /** The response to a request for a page, which replaces [image] when set. */
    @Volatile var response: (suspend (SourcePage) -> RemotePageImage)? = null
    @Volatile var abilities: suspend () -> SourceAbilities = { SourceAbilities(latest = true, filters = emptyList()) }
    @Volatile var cover: suspend (String) -> ByteArray = { ByteArray(0) }

    /** Runs while a source ends, when it answers nothing more. */
    @Volatile var ending: suspend () -> Unit = {}
}

/** Runs scripted sources in place of isolated ones and fails when two run at once. */
internal class FakeRunner(private val server: (SourceStart) -> ScriptedServer = { ScriptedServer() }) : SourceRunner {
    val started = CopyOnWriteArrayList<FakeSource>()

    /** Runs before a source counts as started. */
    @Volatile var starting: suspend (SourceStart) -> Unit = {}

    /** Runs once a source was told to end, before it did. */
    @Volatile var ending: suspend (SourceStart) -> Unit = {}

    override suspend fun start(start: SourceStart): RunningSource {
        check(started.none { it.alive }) { "Another source still runs." }
        starting(start)
        return FakeSource(start, server(start)) { ending(start) }.also { started += it }
    }

    class FakeSource(val start: SourceStart, private val server: ScriptedServer, private val beforeEnd: suspend () -> Unit) : RunningSource {
        private val told = AtomicBoolean()
        val ending = CompletableDeferred<Unit>()

        /** How many calls reached it, also those it refused because it ended. */
        val asked = AtomicInteger()

        /** Whether its process dies by itself. */
        @Volatile var crashed = false
        val alive: Boolean get() = !ending.isCompleted && !crashed
        override val ended: Boolean get() = !alive

        private suspend fun <T> answer(block: suspend () -> T): T {
            asked.incrementAndGet()
            if (ended) throw SourceFailure(SourceProblem.Failed)
            return block().also { if (ended) throw SourceFailure(SourceProblem.Failed) }
        }

        override suspend fun abilities() = answer { server.abilities() }
        override suspend fun cover(address: String) = answer { RemotePageImage(ByteArrayInputStream(server.cover(address))) }
        override suspend fun titles(query: SourceQuery, page: Int) = answer { server.titles(query, page) }
        override suspend fun chapters(title: ListedTitle) = answer { server.chapters(title) }
        override suspend fun pages(chapter: ListedChapter) = answer { server.pages(chapter) }
        override suspend fun image(page: SourcePage) = answer { server.response?.invoke(page) ?: RemotePageImage(ByteArrayInputStream(server.image(page))) }

        override suspend fun end() {
            check(told.compareAndSet(false, true)) { "The source was ended twice." }
            try {
                beforeEnd()
            } finally {
                ending.complete(Unit)
            }
            server.ending()
        }
    }
}

internal fun sourceStart(id: Long = 1) = SourceStart(
    PackageCode(Path.of("extension.apk"), listOf("app.example.Source")), SourceId(id), emptyMap(),
    SourceAccess.Server(SourceServer.parse("https://library.example")!!, "X-API-Key", "secret"),
)

/** The key of a source on the person's server. */
internal val SourceAccess.secret: String get() = (this as SourceAccess.Server).secret
