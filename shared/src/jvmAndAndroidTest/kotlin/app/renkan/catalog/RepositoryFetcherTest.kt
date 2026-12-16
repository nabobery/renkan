package app.renkan.catalog

import app.renkan.catalog.CatalogFixtures.extension
import app.renkan.catalog.CatalogFixtures.source
import app.renkan.library.storage.RefreshProblem
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

internal fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

class RepositoryFetcherTest {

    /** Answers from a fixed table and records every request. */
    private class ScriptedTransport(private val answers: Map<String, CatalogResponse>) : CatalogTransport {
        val requests = mutableListOf<String>()
        val publicOnly = mutableListOf<Boolean>()
        val limits = mutableListOf<Int>()

        override suspend fun get(address: CatalogAddress, maxBytes: Int, publicOnly: Boolean): CatalogResponse {
            requests += address.text
            this.publicOnly += publicOnly
            limits += maxBytes
            return answers[address.text] ?: throw CatalogFetchException(RefreshProblem.Refused)
        }
    }

    private val home = "https://one.example/index.pb"
    private val packages = listOf(extension("app.one", listOf(source(1))))
    private val index = CatalogResponse.Body(gzip(CatalogFixtures.store(packages)))
    private val list = CatalogResponse.Body(gzip(proto { packages.forEach { message(1, it) } }))

    private fun indexNaming(list: String) = CatalogResponse.Body(gzip(CatalogFixtures.store(null, separateListUrl = list)))
    private fun redirect(to: String?) = CatalogResponse.Redirect(to)

    private fun fetch(transport: ScriptedTransport, approved: Set<String> = emptySet(), from: String = home): FetchOutcome = runBlocking {
        val fetcher = RepositoryFetcher(transport)
        fetcher.fetch(assertNotNull(fetcher.address(from)), approved)
    }

    private fun problem(transport: ScriptedTransport, approved: Set<String> = emptySet(), from: String = home): RefreshProblem =
        assertFailsWith<CatalogFetchException> { fetch(transport, approved, from) }.problem

    @Test
    fun redirectsAndListsWithinTheOriginAreFollowed() {
        val transport = ScriptedTransport(mapOf(home to redirect("/v2/index.pb"), "https://one.example/v2/index.pb" to indexNaming("list.pb"), "https://one.example/v2/list.pb" to list))

        val catalog = assertIs<FetchOutcome.Fetched>(fetch(transport)).catalog

        assertEquals(listOf("app.one"), catalog.packages.map { it.packageName })
        assertEquals("list.pb", catalog.separateListUrl)
        assertEquals(listOf(home, "https://one.example/v2/index.pb", "https://one.example/v2/list.pb"), transport.requests)
    }

    @Test
    fun anotherOriginIsNotContactedUntilApproved() {
        val cases = listOf(
            OriginUse.Redirect to ScriptedTransport(mapOf(home to redirect("https://two.example/index.pb"), "https://two.example/index.pb" to index)),
            OriginUse.PackageList to ScriptedTransport(mapOf(home to indexNaming("https://two.example/list.pb"), "https://two.example/list.pb" to list)),
        )
        for ((use, transport) in cases) {
            assertEquals(FetchOutcome.NeedsApproval(use, "https://two.example"), fetch(transport))
            assertEquals(FetchOutcome.NeedsApproval(use, "https://two.example"), fetch(transport, approved = setOf("https://two.example:8443", "https://one.example")))
            assertEquals(listOf(home, home), transport.requests)

            assertIs<FetchOutcome.Fetched>(fetch(transport, approved = setOf("https://two.example")))
            assertEquals(listOf(false, true), transport.publicOnly.takeLast(2))
        }
    }

    @Test
    fun anApprovedOriginCannotLeadToAThirdOne() {
        val transport = ScriptedTransport(mapOf(home to indexNaming("https://two.example/list.pb"), "https://two.example/list.pb" to redirect("https://three.example/list.pb")))

        assertEquals(FetchOutcome.NeedsApproval(OriginUse.Redirect, "https://three.example"), fetch(transport, approved = setOf("https://two.example")))
    }

    @Test
    fun localAddressesAreRefusedEvenWhenApprovedUnlessTheRepositoryIsLocal() {
        for (target in listOf("https://192.168.0.1/index.pb", "https://localhost/index.pb", "https://nas.local/index.pb")) {
            val origin = target.removeSuffix("/index.pb")
            assertEquals(RefreshProblem.LocalAddress, problem(ScriptedTransport(mapOf(home to redirect(target), target to index)), approved = setOf(origin)), target)
            assertEquals(RefreshProblem.LocalAddress, problem(ScriptedTransport(mapOf(home to indexNaming(target))), approved = setOf(origin)), target)
        }
        val fromLocal = ScriptedTransport(mapOf("https://10.0.0.2/a" to redirect("https://10.0.0.3/a"), "https://10.0.0.3/a" to index))
        assertEquals(FetchOutcome.NeedsApproval(OriginUse.Redirect, "https://10.0.0.3"), fetch(fromLocal, from = "https://10.0.0.2/a"))
        assertIs<FetchOutcome.Fetched>(fetch(fromLocal, approved = setOf("https://10.0.0.3"), from = "https://10.0.0.2/a"))
    }

    @Test
    fun aFixtureBuildStillRefusesALocalAddressNamedByARemoteRepository(): Unit = runBlocking {
        val fetcher = RepositoryFetcher(ScriptedTransport(mapOf(home to redirect("http://127.0.0.1:8080/index.pb"))), allowLoopbackHttp = true)

        val failure = assertFailsWith<CatalogFetchException> { fetcher.fetch(assertNotNull(fetcher.address(home)), setOf("http://127.0.0.1:8080")) }

        assertEquals(RefreshProblem.LocalAddress, failure.problem)
    }

    @Test
    fun unusableTargetsAndEndlessRedirectsAreRefused() {
        for (target in listOf(null, "", "http://one.example/index.pb", "https://user@one.example/", "ftp://one.example/", "https://[fe80::1%25nowhere]/", "::")) {
            assertEquals(RefreshProblem.UnusableAddress, problem(ScriptedTransport(mapOf(home to redirect(target)))), "$target")
        }
        assertEquals(RefreshProblem.UnusableAddress, problem(ScriptedTransport(mapOf(home to indexNaming("http://one.example/list.pb")))))

        fun chain(hops: Int) = ScriptedTransport((0 until hops).associate { "https://one.example/$it" to redirect("/${it + 1}") } + ("https://one.example/$hops" to index))
        assertIs<FetchOutcome.Fetched>(fetch(chain(5), from = "https://one.example/0"))
        val tooMany = chain(6)
        assertEquals(RefreshProblem.UnusableAddress, problem(tooMany, from = "https://one.example/0"))
        assertEquals(6, tooMany.requests.size)
        val loop = ScriptedTransport(mapOf(home to redirect(home)))
        assertEquals(RefreshProblem.UnusableAddress, problem(loop))
    }

    @Test
    fun redirectsOfTheIndexAndTheListShareOneLimit() {
        val transport = ScriptedTransport(
            (0 until 3).associate { "https://one.example/$it" to redirect("/${it + 1}") } +
                ("https://one.example/3" to indexNaming("/l0")) +
                (0 until 3).associate { "https://one.example/l$it" to redirect("/l${it + 1}") } + ("https://one.example/l3" to list),
        )
        assertEquals(RefreshProblem.UnusableAddress, problem(transport, from = "https://one.example/0"))
    }

    @Test
    fun damagedAndOversizedCatalogsAreToldApart() {
        val whole = gzip(CatalogFixtures.store(packages))
        fun problemOf(bytes: ByteArray) = problem(ScriptedTransport(mapOf(home to CatalogResponse.Body(bytes))))

        assertEquals(RefreshProblem.InvalidIndex, problemOf("<html>Sign in</html>".encodeToByteArray()))
        assertEquals(RefreshProblem.InvalidIndex, problemOf(ByteArray(0)))
        assertEquals(RefreshProblem.InvalidIndex, problemOf(whole.copyOf(whole.size - 1)))
        assertEquals(RefreshProblem.TooLarge, problemOf(gzip(ByteArray(CatalogLimits().maxInflatedBytes + 1))))
        val text = "a".repeat(CatalogLimits().maxTextBytes)
        assertEquals(RefreshProblem.TooLarge, problemOf(gzip(CatalogFixtures.store(packages, name = text + "a"))))
        val large = extension("app.large", (1L..CatalogLimits().maxPackageBytes / text.length).map { source(it, homeUrl = text) })
        assertEquals(RefreshProblem.TooLarge, problemOf(gzip(CatalogFixtures.store(listOf(large)))))
        assertEquals(RefreshProblem.InvalidIndex, problem(ScriptedTransport(mapOf(home to indexNaming("list.pb"), "https://one.example/list.pb" to CatalogResponse.Body(byteArrayOf(1))))))
    }

    private fun fetchPackage(transport: ScriptedTransport, url: String, approved: Set<String> = emptySet(), from: String = home): PackageFetch = runBlocking {
        val fetcher = RepositoryFetcher(transport)
        fetcher.fetchPackage(assertNotNull(fetcher.address(from)), approved, url, maxBytes = 77)
    }

    @Test
    fun aPackageOnOtherServersAsksForEachBeforeContactingIt() {
        val release = "https://releases.example/one.apk"
        // Hosts sign such links, so the query must arrive exactly as it was given.
        val asset = "https://assets.example/a%2Fb?sp=r&sig=${"aB3%2B%2f".repeat(150)}%3D&name=a+b%20c"
        val transport = ScriptedTransport(mapOf(release to redirect(asset), asset to CatalogResponse.Body(byteArrayOf(1, 2))))

        assertEquals(PackageFetch.NeedsApproval(OriginUse.Package, "https://releases.example"), fetchPackage(transport, release))
        assertEquals(emptyList(), transport.requests)
        assertEquals(PackageFetch.NeedsApproval(OriginUse.Redirect, "https://assets.example"), fetchPackage(transport, release, setOf("https://releases.example")))
        assertEquals(listOf(release), transport.requests)

        val fetched = assertIs<PackageFetch.Fetched>(fetchPackage(transport, release, setOf("https://releases.example", "https://assets.example")))

        assertContentEquals(byteArrayOf(1, 2), fetched.bytes)
        assertEquals(listOf(release, release, asset), transport.requests)
        assertEquals(listOf(true, true, true), transport.publicOnly)
        assertEquals(setOf(77), transport.limits.toSet())
    }

    @Test
    fun aPackageFollowsTheRepositorysAddressRules() {
        val nested = "https://one.example/repo/index.pb"
        val own = ScriptedTransport(mapOf("https://one.example/repo/apk/one.apk" to CatalogResponse.Body(byteArrayOf(1))))
        assertIs<PackageFetch.Fetched>(fetchPackage(own, "apk/one.apk", from = nested))
        assertEquals(listOf(false), own.publicOnly)

        fun problem(url: String, transport: ScriptedTransport = ScriptedTransport(emptyMap()), approved: Set<String> = emptySet()) =
            assertFailsWith<CatalogFetchException> { fetchPackage(transport, url, approved) }.problem.also { assertEquals(emptyList(), transport.requests.filter { "one.example" !in it }) }
        for (url in listOf("", "http://one.example/one.apk", "https://user@one.example/one.apk", "file:///one.apk")) assertEquals(RefreshProblem.UnusableAddress, problem(url), url)
        assertEquals(RefreshProblem.LocalAddress, problem("https://192.168.0.1/one.apk", approved = setOf("https://192.168.0.1")))
        assertEquals(
            RefreshProblem.LocalAddress,
            problem("one.apk", ScriptedTransport(mapOf("https://one.example/one.apk" to redirect("https://nas.local/one.apk"))), setOf("https://nas.local")),
        )
        assertEquals(RefreshProblem.UnusableAddress, problem("one.apk", ScriptedTransport(mapOf("https://one.example/one.apk" to redirect("one.apk")))))
    }
}
