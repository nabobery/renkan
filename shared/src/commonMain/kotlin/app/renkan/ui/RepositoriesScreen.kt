// Based on Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// Based on Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// app/src/main/java/eu/kanade/presentation/more/settings/screen/browse/components/ExtensionStoresScreen.kt
// app/src/main/java/eu/kanade/presentation/more/settings/screen/browse/components/ExtensionStoresContent.kt
// Licensed under the Apache License, Version 2.0.
// Renkan groups repositories by enabled state and shows the last good list, refresh failures and approvals.

package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.activation.Extensions
import app.renkan.activation.ExtensionsState
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.OriginUse
import app.renkan.catalog.RepositoryQuestion
import app.renkan.catalog.SourceRepositories
import app.renkan.catalog.SourceRepository
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

internal val RepositoryContentWidth = 720.dp

/** The repositories the person added, each with where it comes from, how its last refresh went and what it asks. */
@Composable
internal fun RepositoriesScreen(
    repositories: SourceRepositories,
    onBack: () -> Unit,
    onOpen: (RepositoryId) -> Unit,
    modifier: Modifier = Modifier,
    extensions: Extensions? = null,
) {
    val state = repositories.state.collectAsState().value
    val installed = extensions?.state?.collectAsState()?.value
    var adding by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        modifier = modifier,
        topBar = {
            RepositoryTopBar("Extension repositories", "Back to Browse", onBack, state.notice, repositories::dismissNotice)
        },
        bottomBar = {
            if (state.loaded && state.available) {
                val sides = WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                Row(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(sides)).padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Button(onClick = { adding = true }, modifier = Modifier.repositoryContent()) { Text("Add repository") }
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!state.loaded) {
                item(key = "loading") { Explanation("Loading repositories…") }
                return@LazyColumn
            }
            if (!state.available) {
                item(key = "unavailable") { Explanation(REPOSITORIES_UNAVAILABLE) }
                return@LazyColumn
            }
            item(key = "about") {
                Explanation("A repository lists extensions for reading from online sources. Renkan contacts it only when you add or refresh it, and keeps its last list for use offline. Listing an extension doesn't install or trust it.")
            }
            if (state.repositories.isEmpty()) item(key = "empty") { Explanation("You haven't added a repository.") }
            val (enabled, disabled) = state.repositories.partition { it.enabled }
            repositorySection("Enabled repositories", enabled, repositories, onOpen)
            repositorySection("Disabled repositories", disabled, repositories, onOpen)
            if (extensions != null && installed != null) {
                yourExtensions(installed, extensions, state.choices, announce = state.notice == null)
            }
        }
    }
    if (adding && state.loaded && state.available) {
        AddRepositoryDialog(
            onAdd = {
                adding = false
                repositories.add(it)
            },
            onDismiss = { adding = false },
        )
    }
}

private fun LazyListScope.repositorySection(
    title: String,
    entries: List<SourceRepository>,
    repositories: SourceRepositories,
    onOpen: (RepositoryId) -> Unit,
) {
    if (entries.isEmpty()) return
    item(key = "section:$title") { SourceHeading(title) }
    items(entries, key = { "repository:${it.id.value}" }) { repository ->
        RepositoryCard(repository, repositories, onOpen = { onOpen(repository.id) })
    }
}

/** Every extension the person installed or is installing, also those no repository lists any more. */
private fun LazyListScope.yourExtensions(state: ExtensionsState, extensions: Extensions, choices: ContentChoices, announce: Boolean) {
    state.unreadyExplanation()?.let { item(key = "extension-status") { Explanation(it) } }
    if (state.extensions.isEmpty()) return
    val announced = if (announce) state.extensions.asSequence().firstAnnouncedPackage() else null
    item(key = "installed") { SourceHeading("Your extensions") }
    items(state.extensions, key = { "extension:${it.packageName}" }) { status ->
        ExtensionCard(status, extensions, choices, announced == status.packageName, Modifier.repositoryContent())
    }
}

internal const val REPOSITORIES_UNAVAILABLE = "Renkan can't open the library on this device, so repositories aren't available."
internal const val CHECKING_EXTENSIONS = "Checking the extensions on this device…"

/** Why nothing can be installed yet, or null when it can. */
internal fun ExtensionsState.unreadyExplanation(): String? = when {
    !loaded -> CHECKING_EXTENSIONS
    !available -> "Renkan can't check the extensions on this device, so none can be installed or used until it restarts."
    else -> null
}

internal fun Modifier.repositoryContent(): Modifier = widthIn(max = RepositoryContentWidth).fillMaxWidth()

@Composable
internal fun Explanation(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.repositoryContent(), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun RepositoryTopBar(title: String, backLabel: String, onBack: () -> Unit, notice: String?, onDismissNotice: () -> Unit) {
    RepositoryTopBar({ RepositoryTitle(title) }, backLabel, onBack, notice, onDismissNotice)
}

@Composable
internal fun RepositoryTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** The title and, wherever the list below is scrolled to, why the last change was refused. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RepositoryTopBar(title: @Composable () -> Unit, backLabel: String, onBack: () -> Unit, notice: String?, onDismissNotice: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        TopAppBar(
            title = title,
            navigationIcon = { IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = backLabel) } },
        )
        notice?.let { Notice(it, onDismissNotice) }
    }
}

@Composable
private fun Notice(text: String, onDismiss: () -> Unit) {
    val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    Row(Modifier.windowInsetsPadding(sides).padding(horizontal = 16.dp).repositoryContent(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite })
        TextButton(onClick = onDismiss) { Text("Dismiss") }
    }
}

@Composable
private fun AddRepositoryDialog(onAdd: (String) -> Unit, onDismiss: () -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add repository") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Enter the https:// address of the repository's index file, usually ending in index.pb. Only add repositories you trust.")
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("Index address") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(address) }, enabled = address.isNotBlank()) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun RepositoryCard(repository: SourceRepository, repositories: SourceRepositories, onOpen: (() -> Unit)?, clock: Clock = Clock.System) {
    Surface(Modifier.repositoryContent(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(repository.title(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            RepositoryStatus(repository, clock)
            RepositoryActions(repository, repositories, onOpen)
        }
    }
}

/** Where [repository] comes from, what it published last and how its last refresh went. */
@Composable
private fun RepositoryStatus(repository: SourceRepository, clock: Clock) {
    val now = currentMinute(clock, repository.refreshedAt, repository.failure?.at)
    val offsetAt = LocalUtcOffset.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("From ${repository.origin}", style = MaterialTheme.typography.bodyMedium)
        if (repository.enabled) {
            Text("Enabled", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Explanation("Off. Renkan doesn't refresh it, list its extensions or use the ones installed from it.")
        }
        Text(
            text = repository.refreshedAt?.let { at ->
                "Last good list: ${readAgo(at, now, offsetAt)} · ${counted(repository.packageCount, "extension")}, ${counted(repository.sourceCount, "source")}"
            } ?: "Not refreshed yet",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (repository.enabled && repository.refreshing) {
            Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(12.dp))
                Text("Refreshing…", style = MaterialTheme.typography.bodyMedium)
            }
        }
        repository.failure?.let { failure ->
            val needsApproval = failure.reason == RefreshProblem.NeedsApproval
            if (!needsApproval || !repository.enabled || (repository.question == null && !repository.refreshing)) {
                val reason = if (needsApproval && !repository.enabled) "It needed your approval." else failure.reason.explanation()
                // The time stays out of the announced text so its minute ticks are not read out; a new failure replaces the node and is.
                key(failure.at) {
                    Text(
                        text = if (repository.enabled && repository.published != null) {
                            "Last refresh failed. $reason The last list is still available."
                        } else {
                            "Last refresh failed. $reason"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Text(
                    "Failed: ${readAgo(failure.at, now, offsetAt)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RepositoryActions(repository: SourceRepository, repositories: SourceRepositories, onOpen: (() -> Unit)?) {
    var removing by rememberSaveable { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    if (repository.enabled) repository.question?.let { question -> Question(repository, question, repositories) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onOpen != null && repository.enabled && repository.published != null) {
            TextButton(onClick = onOpen) { Text("Show extensions") }
        }
        when {
            !repository.enabled -> TextButton(onClick = { repositories.setEnabled(repository.id, true) }) { Text("Turn on") }
            repository.refreshing -> TextButton(onClick = { repositories.cancelRefresh(repository.id) }) { Text("Cancel refresh") }
            repository.question != null -> Unit
            onOpen == null -> Button(onClick = { repositories.refresh(repository.id) }) { Text("Refresh") }
            else -> TextButton(onClick = { repositories.refresh(repository.id) }) { Text("Refresh") }
        }
        TextButton(onClick = { details = !details }, modifier = Modifier.disclosureButton(details)) {
            Text(if (details) "Hide details" else "Repository details")
        }
        if (repository.enabled) TextButton(onClick = { repositories.setEnabled(repository.id, false) }) { Text("Turn off") }
        TextButton(onClick = { removing = true }) { Text("Remove") }
    }
    if (details) RepositoryDetails(repository)
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove this repository?") },
            text = {
                Text(
                    "Renkan forgets ${repository.origin} and its list of extensions. Your library and reading progress stay. Extensions you installed from it can't be used any more, even if you add the repository again, until you install them again.",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        removing = false
                        repositories.remove(repository.id)
                    },
                ) { Text("Remove repository") }
            },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } },
        )
    }
}

internal fun Modifier.disclosureButton(expanded: Boolean): Modifier = heightIn(min = 48.dp).semantics {
    stateDescription = if (expanded) "Expanded" else "Collapsed"
}

@Composable
private fun RepositoryDetails(repository: SourceRepository) {
    RepositoryDetail("Index", repository.address)
    repository.separateListUrl?.let { RepositoryDetail("Extension list", it) }
    repository.published?.let { published ->
        RepositoryDetail("Signing key stated by the repository", published.signingKey)
        if (published.website.isNotBlank()) RepositoryDetail("Website", published.website)
        published.discord?.takeIf { it.isNotBlank() }?.let { RepositoryDetail("Discord", it) }
    }
}

@Composable
internal fun RepositoryDetail(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Question(repository: SourceRepository, question: RepositoryQuestion, repositories: SourceRepositories) {
    val (text, allow, decline) = when (question) {
        is RepositoryQuestion.ContactOrigin -> Triple(
            originQuestion(repository.origin, question.use, question.origin),
            "Allow server",
            "Don't allow",
        )
        is RepositoryQuestion.AcceptSigningKey -> Triple(
            "This repository now states a different signing key for its extensions. This can mean that someone else controls it. Accept the new key only if the repository announced the change.\n\nBefore: ${question.previous}\nNow: ${question.stated}",
            "Accept new key",
            "Keep the last list",
        )
    }
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("Repository approval", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { repositories.answer(repository.id, question, allow = true) }) { Text(allow) }
                TextButton(onClick = { repositories.answer(repository.id, question, allow = false) }) { Text(decline) }
            }
        }
    }
}

internal fun originQuestion(subject: String, use: OriginUse, origin: String): String = when (use) {
    OriginUse.Redirect -> "$subject sends Renkan to another server, $origin. Allow this repository to use it from now on?"
    OriginUse.PackageList -> "$subject keeps its list of extensions on another server, $origin. Allow this repository to use it from now on?"
    OriginUse.Package -> "$subject keeps its extensions on another server, $origin. Allow this repository to use it from now on?"
}

internal fun SourceRepository.title(): String = published?.name?.ifBlank { null } ?: origin

internal fun counted(count: Int, noun: String): String = if (count == 1) "1 $noun" else "$count ${noun}s"

/** Why [what] could not be fetched. */
internal fun RefreshProblem.explanation(what: String = "list"): String = when (this) {
    RefreshProblem.Unreachable -> "Renkan couldn't reach the server, or the connection broke off."
    RefreshProblem.TimedOut -> "The server took too long to answer."
    RefreshProblem.InsecureConnection -> "The server's secure connection couldn't be verified."
    RefreshProblem.Refused -> "The server didn't provide the $what. Check the address."
    RefreshProblem.UnusableAddress -> "It leads to an address Renkan can't use. Every address must use https://."
    RefreshProblem.LocalAddress -> "It leads to an address on this device or local network, which Renkan doesn't follow."
    RefreshProblem.TooLarge -> "The $what is larger than Renkan accepts."
    RefreshProblem.InvalidIndex -> "What the server sent isn't a $what Renkan can read, or it arrived damaged."
    RefreshProblem.NeedsApproval -> "It needed your approval. Refresh to see the question again."
    RefreshProblem.NotStored -> "The new $what couldn't be saved on this device."
}

/** The time now, updated every minute and at once when any of [shown] changes, so a time just recorded never reads as a future date. */
@Composable
private fun currentMinute(clock: Clock, vararg shown: Any?): Instant {
    var now by remember(clock, *shown) { mutableStateOf(clock.now()) }
    LaunchedEffect(clock, *shown) {
        while (true) {
            delay(1.minutes)
            now = clock.now()
        }
    }
    return now
}
