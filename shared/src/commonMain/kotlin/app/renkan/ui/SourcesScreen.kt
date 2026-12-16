package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.source.OpenedTitle
import app.renkan.source.SourceOffer
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceStanding
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.explanation

/** The sources the person set up, and the ones installed extensions offer. */
@Composable
internal fun SourcesScreen(state: SourcesState, sources: Sources, onBack: () -> Unit, modifier: Modifier = Modifier) {
    // What is typed is never saved with the screen's state, since it holds a key.
    var settingUp by remember { mutableStateOf<SourceOffer?>(null) }
    var changingKey by remember { mutableStateOf<ConfiguredSource?>(null) }
    SourceList("Sources", "Back to library", onBack, state, sources, modifier) {
        if (!state.loaded) return@SourceList
        item {
            Explanation("A source is your own server, read through an extension you installed. Renkan asks it only when you browse it, open a chapter or check for new ones.")
        }
        items(state.sources, key = { it.id.value }) { source -> SourceCard(source, sources, onChangeKey = { changingKey = source }) }
        item {
            Text("Set up a source", Modifier.repositoryContent().semantics { heading() }, style = MaterialTheme.typography.titleLarge)
        }
        if (state.needingUpdate.isNotEmpty()) {
            item {
                val names = state.needingUpdate.joinToString(" and ")
                Explanation("Update $names to set up its sources. The repository lists a newer version than the one you installed. Sources you already set up keep working.")
            }
        } else if (state.offers.isEmpty()) {
            item {
                Explanation("Renkan can set up sources of the Komga extension. Install it from an extension repository first. Other extensions can't be used for reading yet.")
            }
        }
        items(state.offers, key = { "offer:${it.packageName}:${it.sourceId}" }) { offer ->
            Row(Modifier.repositoryContent(), verticalAlignment = Alignment.CenterVertically) {
                Text(offer.name.ifBlank { offer.sourceId.toString() }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { settingUp = offer }) { Text("Set up ${offer.name}") }
            }
        }
    }
    settingUp?.let { offer ->
        SignInDialog("Set up ${offer.name}", asksAddress = true, confirm = "Set up", onDismiss = { settingUp = null }) { address, key ->
            settingUp = null
            sources.setUp(offer, address, key)
        }
    }
    changingKey?.let { source ->
        SignInDialog("Change the key of ${source.name}", asksAddress = false, confirm = "Change key", onDismiss = { changingKey = null }) { _, key ->
            changingKey = null
            sources.changeKey(source.id, key)
        }
    }
}

/** A screen of one list below its title and the last notice. */
@Composable
private fun SourceList(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    state: SourcesState,
    sources: Sources,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = { RepositoryTopBar(title, backLabel, onBack, state.notice, sources::dismissNotice) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceCard(source: ConfiguredSource, sources: Sources, onChangeKey: () -> Unit) {
    var reconnecting by rememberSaveable { mutableStateOf(false) }
    val standing = source.standing
    Surface(Modifier.repositoryContent(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(source.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            Text(source.server, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            standing.explanation()?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (standing == SourceStanding.Ready) Button(onClick = { sources.browse(source.id) }) { Text("Browse ${source.name}") }
                if (standing is SourceStanding.OtherExtension) TextButton(onClick = { reconnecting = true }) { Text("Use the installed extension…") }
                if (standing == SourceStanding.Ready || standing == SourceStanding.KeyMissing) TextButton(onClick = onChangeKey) { Text("Change key") }
                if (standing == SourceStanding.Off) {
                    TextButton(onClick = { sources.setEnabled(source.id, true) }) { Text("Turn on") }
                } else if (standing !is SourceStanding.OtherExtension) {
                    TextButton(onClick = { sources.setEnabled(source.id, false) }) { Text("Turn off") }
                }
            }
        }
    }
    if (reconnecting && standing is SourceStanding.OtherExtension) {
        AlertDialog(
            onDismissRequest = { reconnecting = false },
            title = { Text("Use the installed extension for ${source.name}?") },
            text = {
                Text(
                    "You set this source up with an extension from ${standing.before}. The installed one is from ${standing.address}, signed with ${standing.origin.signer}. " +
                        "It will be able to ask ${source.server} for anything your key allows. What you added and read from this source stays.",
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        reconnecting = false
                        sources.reconnect(source)
                    },
                ) { Text("Use it") }
            },
            dismissButton = { TextButton(onClick = { reconnecting = false }) { Text("Cancel") } },
        )
    }
}

private fun SourceStanding.explanation(): String? = when (this) {
    SourceStanding.Ready -> null
    SourceStanding.Off -> "Off. Renkan doesn't ask it for anything. What you added from it stays."
    SourceStanding.KeyMissing -> "Enter its key again. Renkan can't read the one it kept on this device."
    SourceStanding.ExtensionMissing -> "Its extension isn't installed, or the repository it came from is off or removed."
    is SourceStanding.OtherExtension -> "An extension from another repository or signer is installed. Renkan doesn't use it for this source until you say so."
}

@Composable
private fun SignInDialog(title: String, asksAddress: Boolean, confirm: String, onDismiss: () -> Unit, onConfirm: (address: String, key: String) -> Unit) {
    var address by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Create an API key for Renkan in your server's account settings. Renkan keeps it on this device and adds it to requests itself, without giving it to the extension.")
                if (!asksAddress) {
                    Text("Use a key of the same account. What you added and read belongs to it, so set up another of the extension's sources for another account.")
                }
                if (asksAddress) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        label = { Text("Server address") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    )
                }
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("API key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(address, key) }, enabled = key.isNotBlank() && (!asksAddress || address.isNotBlank())) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** What [browsing]'s source lists, with a search. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceBrowseScreen(browsing: Browsing, state: SourcesState, sources: Sources, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val source = state.sources.firstOrNull { it.id == browsing.source }
    var search by rememberSaveable { mutableStateOf("") }
    SourceList(source?.name.orEmpty(), "Back to sources", onBack, state, sources, modifier) {
        item(key = "queries") {
            Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it.take(MAX_SEARCH_TEXT) },
                    label = { Text("Search this source") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { sources.list(SourceQuery.Search(search.trim())) }),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(browsing.query == SourceQuery.Popular, onClick = { sources.list(SourceQuery.Popular) }, label = { Text("Popular") })
                    FilterChip(browsing.query == SourceQuery.Latest, onClick = { sources.list(SourceQuery.Latest) }, label = { Text("Latest") })
                    FilterChip(browsing.query is SourceQuery.Search, onClick = { sources.list(SourceQuery.Search(search.trim())) }, label = { Text("Search") })
                }
            }
        }
        // A source may list a title more than once, so its key cannot name the row.
        itemsIndexed(browsing.titles) { _, title -> Choice(title.title.ifBlank { title.key }, "Show chapters") { sources.open(title) } }
        item(key = "end") {
            ListEnd(browsing.loading, browsing.problem, sources) {
                if (browsing.hasMore) {
                    TextButton(onClick = sources::more) { Text("Show more") }
                } else if (browsing.titles.isEmpty()) {
                    Explanation("Nothing found.")
                }
            }
        }
    }
}

/** The chapters of [opened], which can be read at once or added to the library. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceTitleScreen(opened: OpenedTitle, state: SourcesState, sources: Sources, onBack: () -> Unit, modifier: Modifier = Modifier) {
    SourceList(opened.title.title, "Back to the list", onBack, state, sources, modifier) {
        val chapters = opened.chapters
        if (chapters != null) {
            item(key = "add") {
                Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (opened.added) Text("In your library", style = MaterialTheme.typography.bodyLarge) else Button(onClick = { sources.add() }) { Text("Add to library") }
                    Text(if (chapters.isEmpty()) "This title has no chapters." else counted(chapters.size, "chapter"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                }
            }
            items(chapters, key = { "chapter:${it.key}" }) { chapter -> Choice(chapter.label(), "Read") { sources.read(chapter.key) } }
        }
        item(key = "end") { ListEnd(opened.loading, opened.problem, sources) {} }
    }
    if (opened.asksSameTitle) {
        AlertDialog(
            onDismissRequest = sources::declineSameTitle,
            title = { Text("Add another “${opened.title.title}”?") },
            text = { Text("Your library already has an edition with this title. This one is kept apart, with its own chapters and reading progress.") },
            confirmButton = { TextButton(onClick = { sources.add(allowSameTitle = true) }) { Text("Add anyway") } },
            dismissButton = { TextButton(onClick = sources::declineSameTitle) { Text("Cancel") } },
        )
    }
}

private fun RemoteChapterListing.label(): String = listOfNotNull(name ?: number?.let { "Chapter $it" } ?: "Chapter", translation).joinToString(" · ")

@Composable
private fun Choice(text: String, action: String, onClick: () -> Unit) {
    Text(text, Modifier.repositoryContent().clickable(onClickLabel = action, onClick = onClick).heightIn(min = 48.dp).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge)
}

/** That more is on its way, why it is not, or [otherwise]. */
@Composable
private fun ListEnd(loading: Boolean, problem: SourceProblem?, sources: Sources, otherwise: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.repositoryContent()) {
        when {
            loading -> Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(12.dp))
                Text("Asking the source…", style = MaterialTheme.typography.bodyMedium)
            }
            problem != null -> {
                Text(problem.explanation(), color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = sources::retry) { Text("Try again") }
            }
            else -> otherwise()
        }
    }
}
