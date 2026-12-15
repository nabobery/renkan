package app.renkan.activation

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import app.renkan.catalog.SourceId
import app.renkan.source.FixtureSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking

/** The real isolated process, with packages from this test's own file. */
class IsolatedTrialTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture = TrialOutcome.Started(listOf(ProvidedSource(SourceId(FixtureSource.ID), "Fixture", "en")))

    private fun trial(tried: Class<*>, runtime: Class<*>? = null) = runBlocking { IsolatedTrial(context).run(code(tried), runtime?.let(::code)) }
    private fun code(entry: Class<*>) = PackageCode(File(context.packageCodePath).toPath(), listOf(entry.name))

    @Test
    fun anExtensionStartsAndListsItsSources() = assertEquals(TrialReport(fixture), trial(FixtureSource::class.java))

    @Test
    fun theRuntimeStartsBesideTheExtensionAndListsItsModules() {
        val modules = listOf(RuntimeModule("images", api = 3, lowestApi = 2))
        assertEquals(TrialReport(fixture, modules), trial(FixtureSource::class.java, FixtureRuntime::class.java))
        assertEquals(TrialReport(TrialOutcome.Started(), modules), trial(FixtureRuntime::class.java))
    }

    @Test
    fun theOneThatEndsTheProcessIsNamed() {
        assertEquals(TrialReport(TrialOutcome.Died), trial(EndingEntry::class.java))
        assertEquals(TrialReport(TrialOutcome.RuntimeFailed(TrialOutcome.Died)), trial(FixtureSource::class.java, EndingEntry::class.java))
        // Nothing of either is left for the next one.
        assertEquals(TrialReport(fixture), trial(FixtureSource::class.java))
    }

    @Test
    fun anExtensionThatDoesNotReturnIsStopped() = runBlocking {
        assertEquals(TrialReport(TrialOutcome.TimedOut), IsolatedTrial(context, timeout = 3.seconds).run(code(StallingEntry::class.java), null))
        assertEquals(TrialReport(fixture), IsolatedTrial(context).run(code(FixtureSource::class.java), null))
    }
}

/** Registers one module, as a Runtime does when it starts. */
class FixtureRuntime : SourceFactory {
    init {
        System.getProperties()[RuntimePackage.REGISTRATION] = mapOf("versionName" to "1", "apis" to mapOf("images" to 3), "minApis" to mapOf("images" to 2), "entries" to mapOf("images" to Any()))
    }

    override fun createSources(): List<Source> = emptyList()
}

class EndingEntry : SourceFactory {
    override fun createSources(): List<Source> {
        Process.killProcess(Process.myPid())
        error("unreachable")
    }
}

class StallingEntry : SourceFactory {
    override fun createSources(): List<Source> {
        while (true) Thread.yield()
    }
}
