package app.renkan.activation

import app.renkan.activation.DesktopExtensionBench.Listing
import app.renkan.catalog.PackageFormat
import app.renkan.catalog.SourceId
import app.renkan.library.storage.libraryTest
import app.renkan.source.SourceNetworkFixture
import app.renkan.source.SourceQuery
import app.renkan.source.WindowsHelperLauncher
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs the real helper host from the helper's own JAR, confined by the launcher's helper mode, behind the real
 * controllers, trial, supervisor, relay and broker, with the calm fixture built from this module's test classes.
 * Extension code runs only where it is confined, so this runs only on Windows; on other systems the parent's side
 * is covered against scripted helpers that run none of the code they receive.
 */
internal class DesktopHelperChainTest : SourceNetworkFixture() {
    private val directory: Path = Files.createTempDirectory("renkan-desktop-chain")
    private val launcher = WindowsHelperLauncher(Path(checkNotNull(System.getProperty("renkan.windowsLauncher")) { "Gradle names the launcher." }))
    private val fixtures = FixtureJars(directory)
    private val packageName = "fixture.calm"
    private val sourceId = 4_242_424_242L

    private fun calm(version: Long, createdId: Long = sourceId) = fixtures.jar(
        packageName, version, "fixture.calm.CalmFactory", "fixture/calm",
        mapOf("calm.properties" to "id=$createdId\nbase=$address\n".encodeToByteArray()),
    )

    @AfterTest
    fun deleteFiles() {
        directory.toFile().walkBottomUp().forEach {
            it.setWritable(true)
            it.delete()
        }
    }

    @Test
    fun aVersionTriedInTheHelperWhileItsTrialIsRecordedBecomesActiveAndItsSourceAsksOnlyThroughTheBroker() = libraryTest { path ->
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), launcher, fixtures.signer)
        try {
            bench.listings = listOf(Listing(packageName, 20, sourceId, calm(20)))
            val installed = bench.install(bench.addRepository(), packageName)
            assertNull(installed.problem)
            assertEquals(listOf(ProvidedSource(SourceId(sourceId), "Calm", "en")), installed.sources)
            val active = assertNotNull(bench.record(packageName).active)
            assertEquals(PackageFormat.Jar, active.format)
            assertEquals(20, active.versionCode)
            // The trial was recorded before Renkan wrote anything to the helper.
            assertEquals(active, bench.recordsAtFirstFrame.first()[packageName]?.probing)

            respond = { it.answer(200, "Calm title".encodeToByteArray()) }
            val (guest, relay) = bench.open(packageName, sourceId, broker())
            assertEquals(listOf("Calm title"), relay.titles(SourceQuery.Popular, 1).titles.map { it.title })
            assertEquals(listOf("/popular?page=1"), seen.map { it.path })
            relay.end()
            assertTrue(guest.awaitExit())
            assertTrue(guest.awaitVerdict().passed, launcher.started.last().launcherLines.joinToString("\n"))
        } finally {
            bench.close()
        }
    }

    @Test
    fun aTrialWhoseHelperEndsWhileTheLauncherHoldsAScanBackBecomesActive() = libraryTest { path ->
        // The test build holds each scan back before it looks. The trial takes less than that, so its helper would end
        // during the first scan unless the launcher kept the helper's hello from Renkan until that scan finished.
        val stalled = WindowsHelperLauncher(
            Path(checkNotNull(System.getProperty("renkan.windowsTestLauncher")) { "Gradle names the test launcher." }),
            environment = mapOf("RENKAN_HELPER_SCAN_STALL_MILLIS" to "3000"),
        )
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), stalled, fixtures.signer)
        try {
            bench.listings = listOf(Listing(packageName, 20, sourceId, calm(20)))
            val installed = bench.install(bench.addRepository(), packageName)
            val lines = stalled.started.last().launcherLines.joinToString("\n")
            assertNull(installed.problem, lines)
            assertEquals(20, assertNotNull(bench.record(packageName).active, lines).versionCode)
            assertTrue("helper scan stalling" in lines, lines)
        } finally {
            bench.close()
        }
    }

    @Test
    fun aVersionWhoseTrialCreatesOtherSourcesLeavesTheActiveOneInPlace() = libraryTest { path ->
        val bench = DesktopExtensionBench.open(path, directory.resolve("store"), launcher, fixtures.signer)
        try {
            bench.listings = listOf(Listing(packageName, 20, sourceId, calm(20)))
            val id = bench.addRepository()
            assertNull(bench.install(id, packageName).problem)
            val before = assertNotNull(bench.record(packageName).active)

            bench.listings = listOf(Listing(packageName, 21, sourceId, calm(21, createdId = sourceId + 1)))
            bench.refresh(id)
            val tried = bench.install(id, packageName)
            assertIs<ExtensionProblem.SourcesDiffer>(tried.problem)
            val after = bench.record(packageName)
            assertEquals(before, after.active)
            assertNull(after.probing)
            assertTrue(bench.recordsAtFirstFrame.all { records -> records[packageName]?.probing != null })
        } finally {
            bench.close()
        }
    }
}
