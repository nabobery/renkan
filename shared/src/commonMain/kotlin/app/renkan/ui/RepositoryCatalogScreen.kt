package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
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
import app.renkan.activation.Extensions
import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.CatalogSource
import app.renkan.catalog.ContentChoices
import app.renkan.catalog.ContentKind
import app.renkan.catalog.ContentWarning
import app.renkan.catalog.ListedPackage
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.SourceCatalog
import app.renkan.catalog.SourceRepositories
import app.renkan.catalog.SourceRepository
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
    val installed = extensions?.state?.collectAsState()?.value
    val state = repositories.state.collectAsState().value
    val repository = state.repositories.firstOrNull { it.id == id }
    val catalog = state.opened?.takeIf { it.repositoryId == id && repository?.enabled == true }?.catalog
    var expanded by rememberSaveable(stateSaver = listSaver<Set<String>, String>({ it.toList() }, { it.toSet() })) { mutableStateOf(emptySet()) }
    val listed = remember(catalog, state.choices) { catalog?.listedBy(state.choices) }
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
            if (repository == null) return@LazyColumn
            item(key = "about") { About(repository, repositories) }
            if (catalog == null || listed == null) return@LazyColumn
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
            extensions(
                listed.packages,
                expanded,
                controls = { extension ->
                    if (extensions != null && installed != null && installed.unreadyExplanation() == null) {
                        ExtensionControls(installed.of(extension.packageName), extensions, extension.packageName, state.choices, offer = id to extension)
                    }
                },
            ) { expanded = expanded.toggled(it) }
        }
    }
}

@Composable
private fun About(repository: SourceRepository, repositories: SourceRepositories) {
    Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        RepositoryStatus(repository)
        Detail("Index", repository.address)
        repository.separateListUrl?.let { Detail("Extension list", it) }
        repository.published?.let { published ->
            Detail("Signing key stated by the repository", published.signingKey)
            if (published.website.isNotBlank()) Detail("Website", published.website)
            published.discord?.takeIf { it.isNotBlank() }?.let { Detail("Discord", it) }
        }
        RepositoryActions(repository, repositories, onOpen = null)
    }
}

@Composable
private fun Detail(label: String, value: String) {
    Text("$label: $value", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    FilterChip(selected = choices.languages.isEmpty(), onClick = { onChoose { it.copy(languages = emptySet()) } }, label = { Text("All languages") })
                }
                items(languages, key = { "language:$it" }) { language ->
                    FilterChip(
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
private fun LazyListScope.extensions(
    packages: List<ListedPackage>,
    expanded: Set<String>,
    controls: @Composable (CatalogPackage) -> Unit,
    onToggle: (String) -> Unit,
) {
    packages.forEachIndexed { index, listed ->
        val name = listed.extension.packageName
        item(key = "package:$name", contentType = "package") {
            Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (index > 0) HorizontalDivider()
                Extension(listed, name in expanded, onToggle = { onToggle(name) })
                controls(listed.extension)
            }
        }
        if (name in expanded) items(listed.sources, key = { "source:${it.id}" }, contentType = { "source" }) { Source(it) }
    }
}

@Composable
private fun Extension(listed: ListedPackage, expanded: Boolean, onToggle: () -> Unit) {
    val extension = listed.extension
    Text(extension.name.ifBlank { extension.packageName }, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    Detail("Package", extension.packageName)
    Detail("Version", "${extension.versionName} · ${extension.contentWarning.label()}")
    Detail("Languages", listed.sources.map { it.language }.distinct().sorted().joinToString { languageLabel(it) }.ifEmpty { "none" })
    (extension.support as? PackageSupport.Unsupported)?.let { unsupported ->
        Text(
            "Not supported: ${unsupported.reasons.distinct().joinToString("; ") { it.label() }}",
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
        TextButton(onClick = onToggle) { Text(if (expanded) "Hide sources" else "Show ${counted(listed.sources.size, "source")}") }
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
        Detail("ID", source.id.toString())
        if (source.homeUrl.isNotBlank()) Detail("Address", source.homeUrl)
        if (source.mirrorUrls.isNotEmpty()) Detail("Mirrors", source.mirrorUrls.joinToString())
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

internal fun ContentWarning.label(): String = ContentKind.of(this)?.let { "Content: ${it.label()}" } ?: "Content: Declared safe"

internal fun UnsupportedReason.label(): String = when (this) {
    is UnsupportedReason.ExtensionLibrary -> "extension library ${declared.ifBlank { "not stated" }}"
    UnsupportedReason.NoAndroidPackage -> "no Android package"
    is UnsupportedReason.UnrecognizedContentWarning -> "unknown content warning $code"
    UnsupportedReason.NoSources -> "no sources"
    is UnsupportedReason.ReservedSourceId -> "reserved source ID $id"
}
