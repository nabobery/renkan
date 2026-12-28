// Based on Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// Based on Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// app/src/main/java/eu/kanade/presentation/browse/ExtensionsScreen.kt
// Licensed under the Apache License, Version 2.0.
// Renkan groups listings by support and shows filtered sources and repository details on request.

package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.activation.ExtensionStatus
import app.renkan.activation.Extensions
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.ListedPackage
import app.renkan.catalog.PackageHost
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceRepositories
import app.renkan.catalog.UnsupportedReason
import app.renkan.catalog.listedBy
import app.renkan.library.storage.RepositoryId

/**
 * What the repository [id] published last: where it comes from, its signing key, and its extensions
 * in the languages and kinds of content the person chose. Addresses are shown as text and never fetched.
 */
@Composable
internal fun RepositoryCatalogScreen(
    id: RepositoryId,
    repositories: SourceRepositories,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    extensions: Extensions? = null,
) {
    val host = repositories.host
    val activation = extensions.takeIf { host == PackageHost.Android }
    val installed = activation?.state?.collectAsState()?.value
    val state = repositories.state.collectAsState().value
    val repository = state.repositories.firstOrNull { it.id == id }
    val catalog = state.opened?.takeIf {
        it.repositoryId == id && repository?.enabled == true && it.snapshot == repository.snapshot
    }?.catalog
    var expanded by rememberSaveable(stateSaver = listSaver<Set<String>, String>({ it.toList() }, { it.toSet() })) { mutableStateOf(emptySet()) }
    val listed = remember(catalog, state.choices) { catalog?.listedBy(state.choices) }
    val listedNames = remember(listed) { listed?.packages.orEmpty().mapTo(hashSetOf()) { it.extension.packageName } }
    val (supported, unsupported) = remember(listed, host) {
        listed?.packages.orEmpty().partition { it.extension.support(host) == PackageSupport.Supported }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            RepositoryTopBar(repository?.title().orEmpty(), "Back to repositories", onBack, state.notice, repositories::dismissNotice)
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
            if (repository == null) return@LazyColumn
            item(key = "about") { RepositoryCard(repository, repositories, onOpen = null) }
            if (!repository.enabled || repository.published == null) return@LazyColumn
            if (catalog == null || listed == null) {
                item(key = "loading") { Explanation("Loading extensions…") }
                return@LazyColumn
            }
            item(key = "choices") { Choices(catalog, state.choices, repositories::choose) }
            item(key = "count") {
                Explanation(
                    listOfNotNull(
                        "Showing ${listed.packages.size} of ${counted(catalog.packages.size, "extension")}.",
                        "${listed.hiddenByContent} hidden by your content choices.".takeIf { listed.hiddenByContent > 0 },
                        "${listed.hiddenByLanguage} hidden by your languages.".takeIf { listed.hiddenByLanguage > 0 },
                    ).joinToString(" "),
                )
            }
            installed?.unreadyExplanation()?.let { item(key = "extensions") { Explanation(it) } }
            fun ExtensionStatus.forCatalog(): ExtensionStatus =
                if (question == null || (question.repositoryId == id && question.snapshot == repository.snapshot)) this
                else copy(question = null)

            val announced = if (state.notice == null && repository.failure == null && repository.question == null) {
                installed?.extensions?.asSequence()
                    ?.filter { it.packageName in listedNames }
                    ?.map { it.forCatalog() }
                    ?.firstAnnouncedPackage()
            } else null
            val controls: @Composable (CatalogPackage) -> Unit = { extension ->
                if (activation != null && installed != null && installed.unreadyExplanation() == null) {
                    val status = installed.of(extension.packageName)
                    val shown = status?.forCatalog()
                    val current = status?.question == shown?.question
                    ExtensionControls(
                        status = shown,
                        extensions = activation,
                        packageName = extension.packageName,
                        choices = state.choices,
                        announce = announced == extension.packageName,
                        offer = (id to extension).takeIf { current && extension.support(host) == PackageSupport.Supported },
                    )
                }
            }
            val toggle: (String) -> Unit = { expanded = expanded.toggled(it) }
            extensionSection("Extensions", supported, expanded, host, catalog.repository.signingKey, controls, toggle)
            extensionSection("Unsupported extensions", unsupported, expanded, host, catalog.repository.signingKey, controls, toggle)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(catalog: SourceCatalog, choices: ContentChoices, onChoose: ((ContentChoices) -> ContentChoices) -> Unit) {
    var choosingLanguages by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Content to list", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Explanation("These choices apply to every repository. Extensions declared safe are always listed.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ContentKind.entries.forEach { kind ->
                FilterChip(
                    modifier = Modifier.heightIn(min = 48.dp),
                    selected = kind in choices.content,
                    onClick = { onChoose { it.copy(content = it.content.toggled(kind)) } },
                    label = { Text(kind.label()) },
                )
            }
        }
        OutlinedButton(onClick = { choosingLanguages = true }) {
            Text(if (choices.languages.isEmpty()) "Languages: all" else "Languages: ${choices.languages.sorted().joinToString { languageLabel(it) }}", maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (choosingLanguages) LanguagesDialog(catalog, choices, onChoose) { choosingLanguages = false }
}

@Composable
private fun LanguagesDialog(catalog: SourceCatalog, choices: ContentChoices, onChoose: ((ContentChoices) -> ContentChoices) -> Unit, onDone: () -> Unit) {
    // Chosen languages this catalog lacks stay listed, so they can be cleared here.
    val languages = remember(catalog, choices.languages) { (catalog.sources.map { it.language } + choices.languages).distinct().sorted() }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Languages") },
        text = {
            LazyColumn {
                item(key = "all") {
                    FilterChip(
                        modifier = Modifier.heightIn(min = 48.dp),
                        selected = choices.languages.isEmpty(),
                        onClick = { onChoose { it.copy(languages = emptySet()) } },
                        label = { Text("All languages") },
                    )
                }
                items(languages, key = { "language:$it" }) { language ->
                    FilterChip(
                        modifier = Modifier.heightIn(min = 48.dp),
                        selected = language in choices.languages,
                        onClick = { onChoose { it.copy(languages = it.languages.toggled(language)) } },
                        label = { Text(languageLabel(language)) },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}

private fun <T> Set<T>.toggled(value: T): Set<T> = if (value in this) this - value else this + value

/** The [packages], and the sources of those [expanded] names, each as its own item so any number can be shown. */
private fun LazyListScope.extensionSection(
    title: String,
    packages: List<ListedPackage>,
    expanded: Set<String>,
    host: PackageHost,
    signingKey: String,
    controls: @Composable (CatalogPackage) -> Unit,
    onToggle: (String) -> Unit,
) {
    if (packages.isEmpty()) return
    item(key = "section:$title", contentType = "header") { SourceHeading(title) }
    packages.forEachIndexed { index, listed ->
        val name = listed.extension.packageName
        item(key = "package:$name", contentType = "package") {
            Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider()
                Extension(listed, host, signingKey, name in expanded, onToggle = { onToggle(name) })
                controls(listed.extension)
            }
        }
        if (name in expanded) items(listed.sources, key = { "source:${it.id}" }, contentType = { "source" }) { Source(it) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Extension(listed: ListedPackage, host: PackageHost, signingKey: String, expanded: Boolean, onToggle: () -> Unit) {
    val extension = listed.extension
    val offer = extension.offer(host)
    Text(extension.name.ifBlank { extension.packageName }, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    RepositoryDetail("Package", extension.packageName)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RepositoryDetail("Version", extension.versionName)
        offer?.let { RepositoryDetail("Format", it.format.name.uppercase()) }
        RepositoryDetail("Languages", listed.sources.map { it.language }.distinct().sorted().joinToString { languageLabel(it) }.ifEmpty { "none" })
        Text(extension.contentWarning.label(), style = MaterialTheme.typography.labelMedium)
    }
    if (host == PackageHost.Desktop && offer != null) {
        RepositoryDetail("Signer stated by repository", signingKey)
        Explanation("Renkan cannot run desktop extensions yet.")
    }
    (extension.support(host) as? PackageSupport.Unsupported)?.let { unsupported ->
        Text(
            "Not supported: ${unsupported.label()}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    val notices = listed.sources.filter { !it.message.isNullOrBlank() }
    if (!expanded && notices.isNotEmpty()) {
        Notice(notices.first())
        if (notices.size > 1) Explanation("${counted(notices.size - 1, "more notice")}. Show the sources to read them.")
    }
    if (listed.sources.isNotEmpty()) {
        TextButton(onClick = onToggle, modifier = Modifier.disclosureButton(expanded)) {
            Text(if (expanded) "Hide sources" else "Show ${counted(listed.sources.size, "source")}")
        }
    }
}

/** What the repository says about [source]. */
@Composable
private fun Notice(source: CatalogSource) {
    Text("Notice for ${source.name.ifBlank { source.id.toString() }}: ${source.message}", style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun Source(source: CatalogSource) {
    Column(Modifier.repositoryContent().padding(start = 16.dp)) {
        Text("${source.name.ifBlank { "Unnamed source" }} · ${languageLabel(source.language)}", style = MaterialTheme.typography.bodyMedium)
        if (!source.message.isNullOrBlank()) Notice(source)
        RepositoryDetail("ID", source.id.toString())
        if (source.homeUrl.isNotBlank()) RepositoryDetail("Address", source.homeUrl)
        if (source.mirrorUrls.isNotEmpty()) RepositoryDetail("Mirrors", source.mirrorUrls.joinToString())
    }
}

private fun languageLabel(code: String): String = when (code) {
    "" -> "Not stated"
    "all" -> "Multiple"
    else -> code
}

private fun ContentKind.label(): String = when (this) {
    ContentKind.Unspecified -> "Not stated"
    ContentKind.Mixed -> "Some adult content"
    ContentKind.Nsfw -> "Adult content"
    ContentKind.Unrecognized -> "Unknown warning"
}

internal fun ContentWarning.label(): String = "Content: ${description()}"

internal fun ContentWarning.description(): String = ContentKind.of(this)?.label() ?: "Declared safe"

internal fun PackageSupport.Unsupported.label(): String = buildList {
    reasons.distinct().mapTo(this) { it.label() }
    when (missingFor) {
        PackageHost.Desktop -> add("no desktop package")
        PackageHost.Other -> add("extensions are unavailable on this device")
        PackageHost.Android -> add("no Android package")
        null -> Unit
    }
}.joinToString("; ")

internal fun UnsupportedReason.label(): String = when (this) {
    is UnsupportedReason.ExtensionLibrary -> "extension library ${declared.ifBlank { "not stated" }}"
    UnsupportedReason.NoAndroidPackage -> "no Android package"
    is UnsupportedReason.UnrecognizedContentWarning -> "unknown content warning $code"
    UnsupportedReason.NoSources -> "no sources"
    is UnsupportedReason.ReservedSourceId -> "reserved source ID $id"
}
