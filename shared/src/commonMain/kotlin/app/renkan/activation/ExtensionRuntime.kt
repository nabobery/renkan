package app.renkan.activation

import app.renkan.library.storage.RepositoryId

/**
 * The Keiyoushi Runtime: a package whose modules other extensions call. It comes from a repository
 * of its own with its own signer, and is approved, tried and kept like an extension. Its listing
 * names one source, but it has none.
 */
object RuntimePackage {
    const val NAME = "keiyoushi.runtime"

    /** The system property under which a loaded Runtime tells extensions about its modules. Code that uses it contains this text. */
    const val REGISTRATION = "keiyoushi.runtime.v1"

    /**
     * Modules that change the process they run in, which is never the one where Renkan shows web pages.
     * `webviewpatch` changes which headers WebView sends.
     */
    internal val INEFFECTIVE = setOf("webviewpatch")
}

/** A module a Runtime offers to extensions that need at least [lowestApi] and at most [api]. */
data class RuntimeModule(val name: String, val api: Int, val lowestApi: Int)

/** An extension asked for the module [name] and treated what the Runtime has of it as [answer]. */
data class ModuleLookup(val name: String, val answer: ModuleAnswer)

enum class ModuleAnswer {
    Accepted,

    /** The Runtime has no such module, or an older version of it than the extension needs. */
    TooOld,

    /** The Runtime has it, but no longer for this extension, or without a function the extension needs. */
    Unsuitable,

    /** The extension refused this module or another one it has, and did not say which. */
    Unclear,
}

/** A repository that lists the Runtime. */
data class RuntimeOffer(val repositoryId: RepositoryId, val repositoryName: String)

/** What an extension that uses the Runtime can expect of it. */
sealed interface RuntimeStatus {
    /** None is installed. [offers] are the repositories that are on and list it. */
    data class Missing(val offers: List<RuntimeOffer>) : RuntimeStatus

    /** The installed one may not be used. */
    data class Unusable(val standing: Standing) : RuntimeStatus

    /** Nothing was seen of the extension together with the installed version since Renkan started. */
    data object NotTried : RuntimeStatus

    /**
     * The extension asked for modules the installed version does not have, or not as the extension
     * needs them. It also asked for those in [ineffective], which have no effect in Renkan either way.
     */
    data class Lacking(val gaps: List<ModuleGap>, val ineffective: List<String> = emptyList()) : RuntimeStatus

    /** The extension found [modules], but they have no effect in Renkan. */
    data class Ineffective(val modules: List<String>) : RuntimeStatus

    /** The extension found every module it asked for so far. It can ask for others later. */
    data class Ready(val modules: List<RuntimeModule>) : RuntimeStatus
}

/** A module an extension needs and did not accept, because of [answer]. [offered] is the version the Runtime has, or null when it has none. */
data class ModuleGap(val name: String, val offered: Int?, val answer: ModuleAnswer)

/**
 * Describes the Runtime to an extension that uses it. [active] is the installed Runtime with its
 * [standing], and [seen] is what the extension's last run showed, together with the Runtime whose
 * file is [usedIn].
 */
internal fun runtimeStatus(
    active: PackageApproval?,
    standing: Standing,
    offers: List<RuntimeOffer>,
    seen: TrialReport?,
    usedIn: Sha256?,
): RuntimeStatus {
    if (active == null) return RuntimeStatus.Missing(offers)
    if (standing != Standing.Usable) return RuntimeStatus.Unusable(standing)
    if (seen == null || usedIn != active.digest) return RuntimeStatus.NotTried
    val offered = seen.modules.associateBy { it.name }
    val gaps = seen.lookups.filter { it.answer != ModuleAnswer.Accepted }.map { ModuleGap(it.name, offered[it.name]?.api, it.answer) }
    val ineffective = seen.lookups.map { it.name }.filter { it in RuntimePackage.INEFFECTIVE }
    if (gaps.isNotEmpty()) return RuntimeStatus.Lacking(gaps, ineffective)
    if (ineffective.isNotEmpty()) return RuntimeStatus.Ineffective(ineffective)
    return RuntimeStatus.Ready(seen.lookups.mapNotNull { offered[it.name] })
}
