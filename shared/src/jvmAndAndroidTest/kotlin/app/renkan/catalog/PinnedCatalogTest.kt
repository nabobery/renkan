package app.renkan.catalog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Replays either pinned Keiyoushi index from December 2026. The 13 December index is revision
 * 0387c71e8e97f3d364edd5c22bb63451aff1d975. The 27 December index was fetched at 13:16:38 UTC.
 * Supply both the compressed index and an independently extracted JSON array of decimal ID
 * strings in index order. Omitting both skips the replay.
 *
 * ```
 * ./gradlew :shared:jvmTest -Prenkan.catalogIndex="$INDEX" -Prenkan.catalogSourceIds="$IDS"
 * ```
 */
class PinnedCatalogTest {

    private val maxSafeInteger = 9_007_199_254_740_991L

    @Test
    fun pinnedIndexKeepsEveryPackageAndExactSourceIdInOrder() {
        val (compressed, expectedIds, pin) = PinnedCatalog.supplied() ?: return
        val catalog = when (val result = CompressedCatalog.decode(compressed)) {
            is CatalogDecoding.Decoded -> result.catalog
            is CatalogDecoding.Rejected -> fail("Rejected: ${result.problem}")
        }

        assertEquals(CatalogRepository("Keiyoushi", "KEI", "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2", "https://keiyoushi.github.io", "https://discord.gg/3FbCpdKbdY", "https://keiyoushi.github.io/android-chrome-192x192.png"), catalog.repository)
        assertEquals(null, catalog.separateListUrl)
        val packages = catalog.packages
        assertEquals(pin.packages, packages.size)
        assertEquals(pin.packages, packages.map { it.packageName }.toSet().size)
        assertEquals(pin.packages, packages.count { it.extensionLibrary == "1.6" })
        assertEquals(pin.packages, packages.count { it.apkUrl.isNotEmpty() && it.jarUrl.isNotEmpty() })
        assertEquals(pin.packages, packages.count { it.support(PackageHost.Android) == PackageSupport.Supported })
        assertEquals(pin.multiSourcePackages, packages.count { it.sources.size > 1 })

        val sources = catalog.sources
        assertEquals(pin.sources, sources.size)
        assertEquals(pin.sources, sources.map { it.id }.toSet().size)
        assertEquals(pin.aboveSafeInteger, sources.count { it.id.value > maxSafeInteger })
        assertEquals(pin.changedByDouble, sources.count { it.id.value.toDouble().toLong() != it.id.value }, "IDs a floating-point round trip changes")

        assertEquals(expectedIds, sources.map { it.id.toString() })
        assertEquals(sources.map { it.id }, expectedIds.map { SourceId.parse(it) ?: fail("Unreadable ID $it") })

        val komga = listOf(4508733312114627536L, 8074481155021144106L, 5132811728275817394L).map(::SourceId)
        val komgaPackages = packages.filter { pkg -> pkg.sources.any { it.id in komga } }
        assertEquals(1, komgaPackages.size)
        assertTrue(komgaPackages.single().sources.map { it.id }.containsAll(komga))

        println("Pinned catalog replayed: ${packages.size} packages, ${sources.size} sources, ${expectedIds.size} IDs matched in order")
    }
}
