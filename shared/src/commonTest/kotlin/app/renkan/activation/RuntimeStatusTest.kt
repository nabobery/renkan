package app.renkan.activation

import app.renkan.catalog.PackageFormat
import app.renkan.library.storage.RepositoryId
import kotlin.test.Test
import kotlin.test.assertEquals

class RuntimeStatusTest {

    private val version = PackageApproval(RepositoryId("r"), RuntimePackage.NAME, Sha256("ab".repeat(32)), 1, Sha256("cd".repeat(32)), PackageFormat.Apk)
    private val offers = listOf(RuntimeOffer(RepositoryId("r"), "One"))

    private fun status(
        active: PackageApproval? = version,
        standing: Standing = Standing.Usable,
        usedIn: Sha256? = version.digest,
        modules: List<RuntimeModule> = emptyList(),
        lookups: List<ModuleLookup> = emptyList(),
    ) = runtimeStatus(active, standing, offers, TrialReport(TrialOutcome.Started(), modules, lookups), usedIn)

    @Test
    fun aMissingRuntimeNamesWhoOffersIt() {
        assertEquals(RuntimeStatus.Missing(offers), status(active = null))
    }

    @Test
    fun aRuntimeThatMayNotBeUsedSaysWhy() {
        for (standing in Standing.entries - Standing.Usable) assertEquals(RuntimeStatus.Unusable(standing), status(standing = standing))
    }

    @Test
    fun aRuntimeTheExtensionHasNotRunWithIsNotJudged() {
        assertEquals(RuntimeStatus.NotTried, status(usedIn = null))
        assertEquals(RuntimeStatus.NotTried, status(usedIn = Sha256("ef".repeat(32))))
        assertEquals(RuntimeStatus.NotTried, runtimeStatus(version, Standing.Usable, offers, null, version.digest))
    }

    @Test
    fun aModuleTheRuntimeLacksOrOffersInAnotherVersionIsNamed() {
        val status = status(
            modules = listOf(RuntimeModule("images", api = 2, lowestApi = 1), RuntimeModule("scripts", api = 1, lowestApi = 1)),
            lookups = listOf(
                ModuleLookup("images", ModuleAnswer.Unsuitable),
                ModuleLookup("scripts", ModuleAnswer.Accepted),
                ModuleLookup("video", ModuleAnswer.TooOld),
            ),
        )

        assertEquals(RuntimeStatus.Lacking(listOf(ModuleGap("images", offered = 2, ModuleAnswer.Unsuitable), ModuleGap("video", offered = null, ModuleAnswer.TooOld))), status)
    }

    @Test
    fun aModuleThatCannotWorkInRenkanIsNeverReady() {
        val modules = listOf(RuntimeModule("webviewpatch", api = 1, lowestApi = 1), RuntimeModule("images", api = 1, lowestApi = 1))

        assertEquals(
            RuntimeStatus.Ineffective(listOf("webviewpatch")),
            status(modules = modules, lookups = modules.map { ModuleLookup(it.name, ModuleAnswer.Accepted) }),
        )
    }

    @Test
    fun aModuleThatCannotWorkInRenkanIsNamedAlsoWhenModulesAreLacking() {
        val modules = listOf(RuntimeModule("webviewpatch", api = 1, lowestApi = 1))
        for (answer in listOf(ModuleAnswer.Accepted, ModuleAnswer.TooOld)) {
            val lookups = listOf(ModuleLookup("webviewpatch", answer), ModuleLookup("images", ModuleAnswer.TooOld))
            assertEquals(listOf("webviewpatch"), (status(modules = modules, lookups = lookups) as RuntimeStatus.Lacking).ineffective)
        }
    }

    @Test
    fun acceptedModulesAreReady() {
        val modules = listOf(RuntimeModule("images", api = 3, lowestApi = 2))

        assertEquals(RuntimeStatus.Ready(modules), status(modules = modules, lookups = listOf(ModuleLookup("images", ModuleAnswer.Accepted))))
        assertEquals(RuntimeStatus.Ready(emptyList()), status(modules = modules))
    }
}
