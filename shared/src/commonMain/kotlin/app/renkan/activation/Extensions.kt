package app.renkan.activation

import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.OriginUse
import app.renkan.catalog.UnsupportedReason
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import kotlinx.coroutines.flow.StateFlow

/**
 * The extensions the person chose to use, each kept as a file only Renkan has.
 *
 * Nothing is downloaded or tried until the person asks for it. A new version is first tried apart from
 * Renkan, without access to the library, files or network, and replaces the active one only when that
 * worked. Until then, and whenever something fails, the active version stays as it was.
 */
interface Extensions {
    val state: StateFlow<ExtensionsState>

    /** Downloads, checks and tries what [repositoryId] lists as [packageName]. Does nothing while something runs for the package. */
    fun install(repositoryId: RepositoryId, packageName: String)

    /** Answers [question], which must still be the one asked about [packageName]. Allowing it continues the installation. */
    fun answer(packageName: String, question: ExtensionQuestion, allow: Boolean)

    /** Runs the active version again to see which sources it creates and what it finds of the Runtime. It stays active however that ends. */
    fun check(packageName: String)

    /** Stops an installation or check. A version that became active by then stays. */
    fun cancel(packageName: String)

    /** Stops an installation and forgets every version of [packageName]. */
    fun remove(packageName: String)
}

/** [loaded] is false until what an earlier run left behind was settled. [available] is false when it could not be. */
data class ExtensionsState(
    val loaded: Boolean = false,
    val available: Boolean = true,
    val extensions: List<ExtensionStatus> = emptyList(),
) {
    fun of(packageName: String): ExtensionStatus? = extensions.firstOrNull { it.packageName == packageName }
}

/** One package that has an [active] version, or for which something runs, is asked or went wrong. */
data class ExtensionStatus(
    val packageName: String,
    val active: PackageApproval? = null,
    /** Whether [active] may be used. */
    val standing: Standing = Standing.Usable,
    val step: ExtensionStep? = null,
    val question: ExtensionQuestion? = null,
    /** How the last installation or check ended, or what the last start found, when that was not as the person wanted. */
    val problem: ExtensionProblem? = null,
    /** The sources [active] created when it last ran since Renkan started, or null when it has not. */
    val sources: List<ProvidedSource>? = null,
    /** The modules [active] offered when it last ran since Renkan started, when it is the Runtime. */
    val modules: List<RuntimeModule> = emptyList(),
    /** What the version tried last, or else [active], can expect of the Runtime, or null when it does not use one. */
    val runtime: RuntimeStatus? = null,
    /** Whether [active] itself uses the Runtime, whatever was tried last. False for the Runtime. */
    val activeUsesRuntime: Boolean = false,
)

enum class ExtensionStep { Downloading, Trying, Checking, Removing }

sealed interface ExtensionQuestion {
    val repositoryId: RepositoryId
    val snapshot: Long

    /** Whether the repository may also be fetched from [origin], which is not its own. */
    data class ContactOrigin(
        override val repositoryId: RepositoryId,
        val repositoryName: String,
        val use: OriginUse,
        val origin: String,
        override val snapshot: Long,
    ) : ExtensionQuestion

    /** Whether to try the version [request] names and use it when it works. */
    data class Approve(
        override val repositoryId: RepositoryId,
        val repositoryName: String,
        val listed: CatalogPackage,
        val request: PackageApproval,
        val reasons: List<ApprovalReason>,
        override val snapshot: Long,
        val contentWarning: ContentWarning,
        val previousWarning: ContentWarning?,
    ) : ExtensionQuestion
}

sealed interface ExtensionProblem {
    data class NotDownloaded(val problem: RefreshProblem) : ExtensionProblem
    data class Unsupported(val reasons: List<UnsupportedReason>) : ExtensionProblem
    data object NotAnExtension : ExtensionProblem

    /** The repository does not offer the version any more. */
    data object NotOffered : ExtensionProblem
    data class Rejected(val problems: List<CandidateProblem>) : ExtensionProblem
    data class TrialFailed(val versionCode: Long, val outcome: TrialOutcome) : ExtensionProblem

    /** The version started, but its sources are not the ones its repository lists for it. */
    data class SourcesDiffer(val versionCode: Long, val differences: List<SourceDifference>) : ExtensionProblem

    /** The Runtime started, but offers no module. */
    data class NoModules(val versionCode: Long) : ExtensionProblem

    /** Renkan ended while it tried the version. It is tried again only when the person asks. */
    data class Interrupted(val versionCode: Long) : ExtensionProblem

    /** The file of the version [damaged] was damaged, so the one before it is active again. */
    data class Restored(val damaged: Long) : ExtensionProblem

    /** The file of [packageName], which is the Runtime or the package itself, could not be read just now. */
    data class NotRead(val packageName: String) : ExtensionProblem

    /** The library could not record the change. */
    data object NotSaved : ExtensionProblem
}

/**
 * What was seen of a package that ran until [outcome]. [modules] are those of the Runtime that ran, and
 * [lookups] the ones the code asked it for until then, also when it failed because of them. All of
 * this is what the code itself says.
 */
data class TrialReport(
    val outcome: TrialOutcome,
    val modules: List<RuntimeModule> = emptyList(),
    val lookups: List<ModuleLookup> = emptyList(),
)

/** How trying a package ended. Everything but [Started] leaves the active version in place. */
sealed interface TrialOutcome {
    /** Its code loaded, started and created [sources], as that code itself says. */
    data class Started(val sources: List<ProvidedSource> = emptyList()) : TrialOutcome

    /** The Runtime it uses ended with [outcome] before any of its own code ran. */
    data class RuntimeFailed(val outcome: TrialOutcome) : TrialOutcome

    /** It needs [missing], which Renkan does not provide. */
    data class Incompatible(val missing: String) : TrialOutcome

    /** Its own code reported [reason]. */
    data class Failed(val reason: String) : TrialOutcome

    /** Its process ended before it answered. */
    data object Died : TrialOutcome
    data object TimedOut : TrialOutcome

    /** The device did not start a separate process, so none of its code ran. */
    data object Unavailable : TrialOutcome
}
