package app.renkan.activation

import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class RuntimeRegistrationTest {

    private val properties = Properties()
    private val entry = Any()

    private fun register(
        apis: Any? = mapOf("images" to 3),
        lowest: Any? = mapOf("images" to 2),
        entries: Any? = mapOf("images" to entry),
    ) {
        properties[RuntimePackage.REGISTRATION] = mapOf("versionCode" to 5, "versionName" to "1.6.5", "apis" to apis, "minApis" to lowest, "entries" to entries)
    }

    /** Looks a module up in the order extensions do, and says why when it refuses it. */
    private fun ask(name: String, needed: Int, fits: Boolean = true): Any? {
        val registration = properties[RuntimePackage.REGISTRATION] as Map<*, *>
        val offered = (registration["apis"] as? Map<*, *>)?.get(name) as? Int
        val found = (registration["entries"] as? Map<*, *>)?.get(name)
        if (offered == null || offered < needed || found == null) return "Update ${registration["versionName"]}"
        val lowest = (registration["minApis"] as? Map<*, *>)?.get(name) as? Int ?: 1
        if (needed < lowest || !fits) return "Update ${registration["versionName"]}"
        return found
    }

    private fun observe() = assertNotNull(RuntimeRegistration.observe(properties))

    @Test
    fun modulesAreReadAsTheRuntimeRegisteredThem() {
        register(apis = mapOf("images" to 3, "scripts" to 1), entries = mapOf("images" to entry, "scripts" to entry))
        assertEquals(listOf(RuntimeModule("images", 3, 2), RuntimeModule("scripts", 1, 1)), observe().modules)
    }

    @Test
    fun whatIsNoModuleIsLeftOut() {
        register(
            apis = mapOf("images" to "3", 4 to 4, "unstarted" to 1, "zero" to 0, "long".repeat(50) to 1, "good" to 1),
            lowest = "none",
            entries = mapOf("images" to entry, 4 to entry, "zero" to entry, "long".repeat(50) to entry, "good" to entry),
        )
        assertEquals(listOf(RuntimeModule("good", 1, 1)), observe().modules)
        register(apis = null)
        assertEquals(emptyList(), observe().modules)
    }

    @Test
    fun nothingRegisteredIsNoRuntime() {
        assertNull(RuntimeRegistration.observe(properties))
        properties[RuntimePackage.REGISTRATION] = "text"
        assertNull(RuntimeRegistration.observe(properties))
    }

    @Test
    fun anExtensionGetsTheModuleItselfAndItsLookupIsSeen() {
        register()
        val registration = observe()
        assertEquals(emptyList(), registration.lookups)
        assertSame(entry, ask("images", needed = 3))
        assertEquals(listOf(ModuleLookup("images", ModuleAnswer.Accepted)), registration.lookups)
    }

    @Test
    fun eachReasonToRefuseAModuleIsToldApart() {
        register(apis = mapOf("images" to 3, "scripts" to 1, "video" to 4), lowest = mapOf("video" to 4), entries = mapOf("images" to entry, "scripts" to entry, "video" to entry))
        val registration = observe()
        ask("scripts", needed = 2)
        ask("sound", needed = 1)
        ask("video", needed = 3)
        assertEquals(
            listOf(
                ModuleLookup("scripts", ModuleAnswer.TooOld),
                ModuleLookup("sound", ModuleAnswer.TooOld),
                ModuleLookup("video", ModuleAnswer.Unsuitable),
            ),
            registration.lookups,
        )
        register()
        val another = observe()
        ask("images", needed = 3, fits = false)
        assertEquals(listOf(ModuleLookup("images", ModuleAnswer.Unsuitable)), another.lookups)
    }

    @Test
    fun aFunctionFoundMissingOnlyWhenCalledCountsAsUnsuitableWhereverItIsReported() {
        register()
        val registration = observe()
        ask("images", needed = 3)
        Thread { (properties[RuntimePackage.REGISTRATION] as Map<*, *>)["versionName"] }.run {
            start()
            join()
        }
        assertEquals(listOf(ModuleLookup("images", ModuleAnswer.Unsuitable)), registration.lookups)
    }

    private fun offerTwo() = register(apis = mapOf("images" to 3, "scripts" to 1), lowest = null, entries = mapOf("images" to entry, "scripts" to entry))
    private fun registered() = properties[RuntimePackage.REGISTRATION] as Map<*, *>
    private fun onAnotherThread(run: () -> Unit) = Thread(run).run {
        start()
        join()
    }

    @Test
    fun aRefusalIsNotBlamedOnWhatAnotherThreadAskedForMeanwhile() {
        offerTwo()
        val registration = observe()
        (registered()["apis"] as Map<*, *>)["sound"]
        onAnotherThread { ask("images", needed = 3) }
        registered()["versionName"]
        assertEquals(setOf(ModuleLookup("images", ModuleAnswer.Accepted), ModuleLookup("sound", ModuleAnswer.TooOld)), registration.lookups.toSet())
    }

    @Test
    fun aModuleThatServedOneRequestCanBeTooOldForAnother() {
        register()
        val registration = observe()
        ask("images", needed = 3)
        ask("images", needed = 4)
        assertEquals(listOf(ModuleLookup("images", ModuleAnswer.TooOld)), registration.lookups)
    }

    @Test
    fun aRefusalThatCouldBeOfSeveralModulesNamesThemAsUnclear() {
        offerTwo()
        val registration = observe()
        ask("images", needed = 3)
        ask("scripts", needed = 1)
        ask("sound", needed = 1)
        registered()["versionName"]
        assertEquals(
            listOf(ModuleLookup("images", ModuleAnswer.Unclear), ModuleLookup("scripts", ModuleAnswer.Unclear), ModuleLookup("sound", ModuleAnswer.TooOld)),
            registration.lookups,
        )
    }

    @Test
    fun aModuleRefusedByOneRequestStillCountsWhenALaterRefusalNamesNone() {
        offerTwo()
        val registration = observe()
        ask("images", needed = 3)
        ask("scripts", needed = 1)
        ask("images", needed = 4)
        // Can be a function either of them lacks, for a request that got images before.
        registered()["versionName"]
        assertEquals(listOf(ModuleLookup("images", ModuleAnswer.TooOld), ModuleLookup("scripts", ModuleAnswer.Unclear)), registration.lookups)
    }
}
