package app.renkan.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Replays the Keiyoushi index at revision 0387c71e8e97f3d364edd5c22bb63451aff1d975 when its bytes
 * are supplied, because the repository does not include third-party catalogs. Pass the index and a
 * JSON array of its source IDs as decimal strings, extracted independently in index order:
 *
 * ```
 * ./gradlew :shared:jvmTest -Prenkan.catalogIndex=/path/to/index.pb -Prenkan.catalogSourceIds=/path/to/ids.json
 * ```
 *
 * Without both properties the test checks nothing.
 */
class PinnedCatalogTest {

    private val maxSafeInteger = 9_007_199_254_740_991L

    @Test
    fun pinnedIndexKeepsEveryPackageAndExactSourceIdInOrder() {
        val (compressed, expectedIds) = PinnedCatalog.supplied() ?: return
        val catalog = when (val result = CompressedCatalog.decode(compressed)) {
            is CatalogDecoding.Decoded -> result.catalog
            is CatalogDecoding.Rejected -> fail("Rejected: ${result.problem}")
        }

        assertEquals(CatalogRepository("Keiyoushi", "KEI", "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2", "https://keiyoushi.github.io", "https://discord.gg/3FbCpdKbdY", "https://keiyoushi.github.io/android-chrome-192x192.png"), catalog.repository)
        assertEquals(null, catalog.separateListUrl)
        val packages = catalog.packages
        assertEquals(1_732, packages.size)
        assertEquals(1_732, packages.map { it.packageName }.toSet().size)
        assertEquals(1_732, packages.count { it.extensionLibrary == "1.6" })
        assertEquals(1_732, packages.count { it.apkUrl.isNotEmpty() && it.jarUrl.isNotEmpty() })
        assertEquals(1_732, packages.count { it.support(PackageHost.Android) == PackageSupport.Supported })
        assertEquals(125, packages.count { it.sources.size > 1 })

        val sources = catalog.sources
        assertEquals(2_849, sources.size)
        assertEquals(2_849, sources.map { it.id }.toSet().size)
        assertEquals(2_842, sources.count { it.id.value > maxSafeInteger })
        assertEquals(2_827, sources.count { it.id.value.toDouble().toLong() != it.id.value }, "IDs a floating-point round trip changes")

        assertEquals(expectedIds, sources.map { it.id.toString() })
        assertEquals(sources.map { it.id }, expectedIds.map { SourceId.parse(it) ?: fail("Unreadable ID $it") })

        val komga = listOf(4508733312114627536L, 8074481155021144106L, 5132811728275817394L).map(::SourceId)
        val komgaPackages = packages.filter { pkg -> pkg.sources.any { it.id in komga } }
        assertEquals(1, komgaPackages.size)
        assertTrue(komgaPackages.single().sources.map { it.id }.containsAll(komga))

        println("Pinned catalog replayed: ${packages.size} packages, ${sources.size} sources, ${expectedIds.size} IDs matched in order")
    }
}
