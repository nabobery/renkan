package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.activation.ApprovalReason
import app.renkan.activation.CandidateProblem
import app.renkan.activation.ExtensionProblem
import app.renkan.activation.ExtensionQuestion
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.ExtensionStep
import app.renkan.activation.Extensions
import app.renkan.activation.ModuleAnswer
import app.renkan.activation.ModuleGap
import app.renkan.activation.PackageApproval
import app.renkan.activation.ProvidedSource
import app.renkan.activation.RuntimePackage
import app.renkan.activation.RuntimeStatus
import app.renkan.activation.SourceDifference
import app.renkan.activation.Standing
import app.renkan.activation.TrialOutcome
import app.renkan.activation.chosenBy
import app.renkan.activation.differencesFrom
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.PackageSupport
import app.renkan.library.storage.RepositoryId

private val ExtensionStatus.hasMessage: Boolean
    get() = step != null || question != null || problem != null

private val ExtensionStatus.hasStandingFailure: Boolean
    get() = active != null && when (standing) {
        Standing.Damaged, Standing.Unreadable, Standing.Revoked -> true
        Standing.Usable, Standing.TurnedOff -> false
    }

/** A step, question or problem on any package goes before a standing failure, which stays on screen until it is resolved. */
internal fun Sequence<ExtensionStatus>.firstAnnouncedPackage(): String? =
    (firstOrNull { it.hasMessage } ?: firstOrNull { it.hasStandingFailure })?.packageName

/** One of the person's extensions by its package name, whether or not a repository still lists it. */
@Composable
internal fun ExtensionCard(status: ExtensionStatus, extensions: Extensions, choices: ContentChoices, announce: Boolean, modifier: Modifier = Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(status.packageName, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            ExtensionControls(status, extensions, status.packageName, choices, announce)
        }
    }
}

/**
 * What Renkan has of a package, what runs, is asked or went wrong, and what can be done. Sources are
 * shown in the languages of [choices]. [offer] is what a repository lists.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExtensionControls(
    status: ExtensionStatus?,
    extensions: Extensions,
    packageName: String,
    choices: ContentChoices,
    announce: Boolean,
    offer: Pair<RepositoryId, CatalogPackage>? = null,
) {
    var removing by rememberSaveable { mutableStateOf(false) }
    val step = status?.step
    val announcement = Modifier.announcement(announce)
    val active = status?.active?.takeIf { status.standing == Standing.Usable }
    status?.active?.let { installed ->
        Text("Installed: version code ${installed.versionCode}", style = MaterialTheme.typography.bodyMedium)
        status.standing.explanation()?.let { ErrorText(it, if (status.hasMessage) Modifier else announcement) }
        if ((status.standing == Standing.Damaged || status.standing == Standing.Unreadable) && offer != null && offer.second.versionCode < installed.versionCode) {
            Text("This repository lists only an older version. To use that one, remove this extension first and then install it.", style = MaterialTheme.typography.bodyMedium)
        }
        if (packageName == RuntimePackage.NAME) {
            if (status.modules.isNotEmpty()) Text("Modules: ${status.modules.joinToString { "${it.name} ${it.api}" }}", style = MaterialTheme.typography.bodyMedium)
        } else {
            status.sources?.let { Text(it.summary(choices), style = MaterialTheme.typography.bodyMedium) }
        }
    }
    status?.runtime?.let { Text(it.explanation(), style = MaterialTheme.typography.bodyMedium) }
    if (step != null) {
        Progress(step, announcement)
        if (step == ExtensionStep.Trying && active != null) Text("Version code ${active.versionCode} remains in use until the trial succeeds.")
    } else if (status?.question != null) {
        ExtensionQuestionCard(status.question, status, extensions, announce)
    } else if (status?.problem != null) {
        ErrorText(status.problem.explanation(status.usableVersion()), announcement)
        if (active != null && status.problem.keepsVersion()) {
            Text("Version code ${active.versionCode} remains in use.", style = MaterialTheme.typography.bodyMedium)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val actionSize = Modifier.heightIn(min = 48.dp)
        if (step != null) {
            if (step != ExtensionStep.Removing) {
                TextButton(onClick = { extensions.cancel(packageName) }, modifier = actionSize) {
                    Text(if (step == ExtensionStep.Checking) "Stop checking" else "Cancel installation")
                }
            }
            return@FlowRow
        }
        if (offer != null && status?.question == null) {
            status.installLabel(offer.second)?.let { label ->
                TextButton(onClick = { extensions.install(offer.first, packageName) }, modifier = actionSize) { Text(label) }
            }
        }
        (status?.runtime as? RuntimeStatus.Missing)?.offers?.forEach { runtime ->
            TextButton(onClick = { extensions.install(runtime.repositoryId, RuntimePackage.NAME) }, modifier = actionSize) {
                Text("Install Runtime from ${runtime.repositoryName.ifBlank { "its repository" }}")
            }
        }
        if (status?.active != null && status.standing == Standing.Usable && status.question == null) {
            TextButton(onClick = { extensions.check(packageName) }, modifier = actionSize) { Text("Check now") }
        }
        if (status?.problem != null) {
            TextButton(onClick = { extensions.cancel(packageName) }, modifier = actionSize) { Text("Dismiss") }
        }
        if (status?.active != null) {
            TextButton(onClick = { removing = true }, modifier = actionSize) { Text("Remove extension") }
        }
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove this extension?") },
            text = { Text("Renkan stops using $packageName and deletes its copies, including the earlier version it keeps, when it next starts. Your library and reading progress stay.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        removing = false
                        extensions.remove(packageName)
                    },
                ) { Text("Delete extension") }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } },
        )
    }
}

/** The installed version unless only installing it again can help. What was tried then may be another file with its version code. */
private fun ExtensionStatus.usableVersion(): PackageApproval? = active.takeUnless { standing == Standing.Damaged || standing == Standing.Revoked }

private fun ExtensionStatus?.installLabel(listed: CatalogPackage): String? {
    val active = this?.active
    return when {
        active == null -> "Install"
        listed.versionCode < active.versionCode -> null
        standing == Standing.Damaged || standing == Standing.Unreadable || standing == Standing.Revoked -> "Install again"
        listed.versionCode > active.versionCode -> "Update"
        else -> null
    }
}

@Composable
private fun ErrorText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier,
    )
}

/** Marks the text that tells what changed, so a screen reader reads it out when [announce] holds. */
private fun Modifier.announcement(announce: Boolean): Modifier =
    if (announce) semantics { liveRegion = LiveRegionMode.Polite } else this

@Composable
private fun Progress(step: ExtensionStep, modifier: Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 2.dp)
        Spacer(Modifier.size(12.dp))
        Text(
            when (step) {
                ExtensionStep.Downloading -> "Downloading and checking…"
                ExtensionStep.Trying -> "Trying the extension…"
                ExtensionStep.Checking -> "Checking the extension…"
                ExtensionStep.Removing -> "Removing…"
            },
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtensionQuestionCard(
    question: ExtensionQuestion,
    status: ExtensionStatus,
    extensions: Extensions,
    announce: Boolean,
) {
    val approval = question is ExtensionQuestion.Approve
    val announcement = Modifier.announcement(announce)
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (question) {
                is ExtensionQuestion.ContactOrigin -> Text(
                    originQuestion(question.repositoryName.ifBlank { "The repository" }, question.use, question.origin),
                    modifier = announcement,
                    style = MaterialTheme.typography.bodyMedium,
                )
                is ExtensionQuestion.Approve -> ApprovalDetails(question, status, announce)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { extensions.answer(status.packageName, question, allow = true) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (approval) "Approve and try" else "Allow server") }
                TextButton(
                    onClick = { extensions.answer(status.packageName, question, allow = false) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (approval) "Cancel" else "Don't allow") }
            }
        }
    }
}

@Composable
private fun ApprovalDetails(question: ExtensionQuestion.Approve, status: ExtensionStatus, announce: Boolean) {
    val request = question.request
    val listed = question.listed
    Text(
        "Review ${listed.name.ifBlank { request.packageName }}",
        modifier = Modifier.announcement(announce).semantics { heading() },
        style = MaterialTheme.typography.titleLarge,
    )
    Text("Package: ${request.packageName}", style = MaterialTheme.typography.bodyMedium)
    Text("Repository: ${question.repositoryName.ifBlank { question.repositoryId.value }}", style = MaterialTheme.typography.bodyMedium)
    Text("Version: ${listed.versionName.ifBlank { "not stated" }} (code ${request.versionCode})", style = MaterialTheme.typography.bodyMedium)
    Text("Package format: ${request.format.name.uppercase()}", style = MaterialTheme.typography.bodyMedium)
    Text("Signing key: ${request.signer}", style = MaterialTheme.typography.bodyMedium)
    HorizontalDivider()
    Text("Why Renkan asks", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    question.reasons.forEach { reason ->
        Text(reason.explanation(), style = MaterialTheme.typography.bodyMedium)
        if (reason is ApprovalReason.SignerChanged) Text("Previous signing key: ${reason.previous}")
        if (reason is ApprovalReason.SameVersionRebuilt) Text("File SHA-256: ${request.digest}")
    }
    Text("Package content: ${question.contentWarning.description()}")
    if (question.contentWarning != listed.contentWarning) Text("Listed content: ${listed.contentWarning.description()}")
    if (question.previousWarning != null) {
        Text("Previous content: ${question.previousWarning.description()}")
    } else if (status.active != null) {
        Text("The previous version's content warning is unknown.")
    }
    val runtime = request.packageName == RuntimePackage.NAME
    if (!runtime) SourceChanges(listed, status)
    HorizontalDivider()
    Text("What happens next", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    Text("Renkan first tries its code in a separate process that can't reach your library, files or network.")
    Text(
        if (runtime) "The Runtime must start and offer modules. It then runs alongside each extension that uses it."
        else "The version becomes active only if it starts with the sources the repository lists.",
    )
    Text("Approve only if you trust this repository and signer. Renkan may try newer versions from the same repository and signer without asking again.")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceChanges(listed: CatalogPackage, status: ExtensionStatus) {
    val previous = status.sources
    val rows = remember(listed, previous) { listed.sourceChanges(previous) }
    Text(if (previous == null) "Listed sources" else "Source changes", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
    if (previous == null && status.active != null) Text("The previous source list is unavailable.")
    if (rows.isEmpty()) Text("Source IDs and languages are unchanged.")
    var first by remember(rows) { mutableIntStateOf(0) }
    val end = minOf(first + MAX_NAMED, rows.size)
    rows.subList(first, end).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    if (rows.size > MAX_NAMED) {
        Text("Showing ${first + 1}–$end of ${rows.size}", style = MaterialTheme.typography.labelMedium)
        FlowRow {
            TextButton(
                onClick = { first = maxOf(0, first - MAX_NAMED) },
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = first > 0,
            ) { Text("Previous sources") }
            TextButton(
                onClick = { first = end },
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = end < rows.size,
            ) { Text("Next sources") }
        }
    }
}

private fun CatalogPackage.sourceChanges(previous: List<ProvidedSource>?): List<String> {
    if (previous == null) return sources.map { "${it.name} (${it.language}, ID ${it.id})" }
    val before = previous.associateBy { it.id }
    val after = sources.associateBy { it.id }
    return differencesFrom(previous).map { change ->
        val id = change.id
        when (change) {
            is SourceDifference.NotProvided -> after.getValue(id).let { "Added: ${it.name} (${it.language}, ID $id)" }
            is SourceDifference.NotListed -> before.getValue(id).let { "Removed: ${it.name} (${it.language}, ID $id)" }
            is SourceDifference.OtherLanguage -> "Language changed: ${after.getValue(id).name} (ID $id) from ${change.provided} to ${change.listed}"
            is SourceDifference.Repeated -> "The previous version repeated source ID $id."
        }
    }
}

private fun ExtensionProblem.keepsVersion() =
    this is ExtensionProblem.TrialFailed || this is ExtensionProblem.SourcesDiffer || this is ExtensionProblem.NoModules || this is ExtensionProblem.Interrupted

private fun ApprovalReason.explanation(): String = when (this) {
    ApprovalReason.NotYetApproved -> "You haven't approved this extension from this repository yet."
    is ApprovalReason.RepositoryChanged -> "The version you use came from another repository."
    is ApprovalReason.SignerChanged -> "It is signed with another key than the version you use. This can mean that someone else made it."
    is ApprovalReason.SameVersionRebuilt -> "Its file differs from the one you have with the same version number."
    is ApprovalReason.OlderThanApproved -> "It is older than the version you approved (code $approved)."
    is ApprovalReason.ContentUnderstated -> "The package warns of more content than the repository lists."
}

private fun Standing.explanation(): String? = when (this) {
    Standing.Usable -> null
    Standing.Damaged -> "Its file is damaged or missing, so Renkan can't use it. Install it again."
    Standing.Unreadable -> "Renkan couldn't read its file when it started, so it isn't used now. Restart Renkan, or install it again."
    Standing.TurnedOff -> "Its repository is turned off, so Renkan doesn't use it."
    Standing.Revoked -> "Its repository was removed, so Renkan doesn't use it any more."
}

private fun List<ProvidedSource>.summary(choices: ContentChoices): String {
    val shown = chosenBy(choices)
    return when {
        isEmpty() -> "It has no sources."
        shown.isEmpty() -> "None of its ${counted(size, "source")} is in a language you chose."
        else -> buildString {
            append(if (shown.size == size) "Sources: " else "Sources in your languages: ")
            append(shown.take(MAX_NAMED).joinToString { "${it.name} (${it.language.ifBlank { "no language" }})" })
            if (shown.size > MAX_NAMED) append(" and ${shown.size - MAX_NAMED} more")
        }
    }
}

private const val MAX_NAMED = 5

private fun RuntimeStatus.explanation(): String = when (this) {
    is RuntimeStatus.Missing -> "Parts of this extension need the Keiyoushi Runtime, which isn't installed. " +
        if (offers.isEmpty()) "Add a repository that lists ${RuntimePackage.NAME} to install it." else "Renkan asks for your approval under Your extensions."
    is RuntimeStatus.Unusable -> "Parts of this extension need the Keiyoushi Runtime. " + when (standing) {
        Standing.TurnedOff -> "Turn its repository on to use it."
        Standing.Unreadable -> "Renkan couldn't read the Runtime's file when it started. Restart Renkan, or install the Runtime again."
        Standing.Damaged, Standing.Revoked, Standing.Usable -> "Install it again to use it."
    }
    RuntimeStatus.NotTried -> "This extension uses the Keiyoushi Runtime. Check it to see whether the installed version has what it needs."
    is RuntimeStatus.Lacking -> (gaps.map { it.explanation() } + listOfNotNull(ineffective.takeIf { it.isNotEmpty() }?.ineffectiveness())).joinToString(" ")
    is RuntimeStatus.Ineffective -> modules.ineffectiveness()
    is RuntimeStatus.Ready ->
        if (modules.isEmpty()) "This extension uses the Keiyoushi Runtime, but asked it for nothing when it started."
        else "The Keiyoushi Runtime has what this extension asked for: ${modules.joinToString { it.name }}."
}

private fun List<String>.ineffectiveness(): String =
    "This extension uses ${joinToString()} of the Keiyoushi Runtime, which has no effect in Renkan. Whatever depends on it, such as signing in, may not work."

private fun ModuleGap.explanation(): String = when {
    offered == null -> "The installed Keiyoushi Runtime has no $name, which this extension needs. Update the Runtime."
    answer == ModuleAnswer.TooOld -> "This extension needs a newer $name than version $offered of the installed Keiyoushi Runtime. Update the Runtime."
    answer == ModuleAnswer.Unclear -> "$name of the installed Keiyoushi Runtime may not fit this extension. Update both."
    else -> "$name of the installed Keiyoushi Runtime doesn't fit this extension. Update both."
}

private fun ExtensionProblem.explanation(active: PackageApproval?): String = when (this) {
    is ExtensionProblem.NotDownloaded -> "The extension wasn't installed. ${problem.explanation("extension")}"
    is ExtensionProblem.Unsupported -> "Renkan can't use this extension: ${reasons.distinct().joinToString("; ") { it.label() }}."
    ExtensionProblem.NotAnExtension -> "What the server sent isn't an extension whose signature covers the whole file, or it arrived damaged. Nothing of it ran."
    ExtensionProblem.NotOffered -> "The repository changed meanwhile. Try again."
    is ExtensionProblem.Rejected -> "The extension wasn't installed, and nothing of it ran. ${problems.joinToString(" ") { it.explanation() }}"
    is ExtensionProblem.TrialFailed -> "${notAccepted(versionCode, active)} ${outcome.explanation()}"
    is ExtensionProblem.SourcesDiffer -> "${notAccepted(versionCode, active)} Its sources aren't the ones the repository lists: ${differences.explanation()}."
    is ExtensionProblem.NoModules -> "${notAccepted(versionCode, active)} It offers no modules to other extensions."
    is ExtensionProblem.Interrupted -> "Renkan stopped while it tried version code $versionCode. ${notAccepted(versionCode, active)} Renkan tries it again only if you ask."
    is ExtensionProblem.Restored -> "The file of version code $damaged was damaged, so Renkan went back to the version before it."
    is ExtensionProblem.NotRead ->
        "Renkan couldn't read ${if (packageName == RuntimePackage.NAME) "the file of the Keiyoushi Runtime" else "the extension's file"} just now, so nothing was tried. Try again."
    ExtensionProblem.NotSaved -> "Renkan couldn't save that change. Try again."
}

private fun notAccepted(versionCode: Long, active: PackageApproval?): String =
    if (active?.versionCode == versionCode) "Version code $versionCode stays installed, but failed the check." else "Version code $versionCode wasn't installed."

private fun List<SourceDifference>.explanation(): String = groupBy { it::class }.values.joinToString { same ->
    val sources = counted(same.size, "source")
    when (same.first()) {
        is SourceDifference.NotProvided -> "$sources missing"
        is SourceDifference.NotListed -> "$sources not listed"
        is SourceDifference.OtherLanguage -> "$sources in another language"
        is SourceDifference.Repeated -> "$sources with a repeated ID"
    }
}

private fun TrialOutcome.explanation(): String = when (this) {
    is TrialOutcome.Started -> "It started."
    is TrialOutcome.RuntimeFailed -> "The Keiyoushi Runtime it uses failed first. ${outcome.explanation()}"
    is TrialOutcome.Incompatible -> "It isn't compatible with this version of Renkan, which doesn't provide everything it needs: $missing"
    is TrialOutcome.Failed -> "It couldn't start: $reason"
    TrialOutcome.Died -> "It ended unexpectedly."
    TrialOutcome.TimedOut -> "It didn't respond in time."
    TrialOutcome.Unavailable -> "This device didn't start the separate process Renkan runs extensions in, so nothing of it ran."
}

private fun CandidateProblem.explanation(): String = when (this) {
    is CandidateProblem.BytesChanged -> "Its file changed after the download."
    is CandidateProblem.UnsupportedListing -> "Renkan can't use it: ${PackageSupport.Unsupported(reasons, missingFor).label()}."
    is CandidateProblem.DifferentPackage -> "The repository lists $listed, but the file is $found."
    is CandidateProblem.DifferentVersion -> "The repository lists version code $listed, but the file is $found."
    is CandidateProblem.UnsupportedLibrary -> "It needs extension library ${found ?: "not stated"}, which Renkan doesn't support."
    is CandidateProblem.DifferentLibrary -> "The repository lists extension library $listed, but the file needs $found."
    CandidateProblem.Unsigned -> "It isn't signed."
    is CandidateProblem.UnexpectedSigner -> "It isn't signed only with the key the repository states."
    is CandidateProblem.OlderThanInstalled -> "It is older than the installed version code $installed."
    is CandidateProblem.OlderThanActive -> "It is older than the installed version code $active."
}
