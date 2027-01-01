// Based on Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/BrowseSourceScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/GlobalSearchScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/components/BaseSourceItem.kt
// app/src/main/java/eu/kanade/presentation/browse/components/BrowseSourceList.kt
// app/src/main/java/eu/kanade/presentation/browse/components/GlobalSearchResultItems.kt
// Also based on Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/BrowseSourceScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/GlobalSearchScreen.kt
// app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/browse/SourceFilterDialog.kt
// Licensed under the Apache License, Version 2.0.
// Renkan changed the screens to group sources by availability, use its own account, setup and saved search actions,
// show covers only when browsing one source and offer paging and retries for each source separately.

package app.renkan.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.discovery.PageStatus
import app.renkan.discovery.SearchState
import app.renkan.discovery.SourceResults
import app.renkan.library.storage.EditionId
import app.renkan.library.storage.RemoteChapterListing
import app.renkan.library.storage.SavedSearch
import app.renkan.library.storage.SiteOrigin
import app.renkan.library.storage.SourceInstanceId
import app.renkan.source.Browsing
import app.renkan.source.ConfiguredSource
import app.renkan.source.KeyStoreProblem
import app.renkan.source.ListedTitle
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.source.OpenedTitle
import app.renkan.source.SearchedSource
import app.renkan.source.SourceOffer
import app.renkan.source.SourceProblem
import app.renkan.source.SourceQuery
import app.renkan.source.SourceStanding
import app.renkan.source.SourceStatus
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.TitleStatus
import app.renkan.source.canRetry
import app.renkan.source.explanation
import app.renkan.source.linkIn
import app.renkan.source.mayGoOn
import app.renkan.source.sourceProblem
import app.renkan.source.status

/** The sources the person set up, and the ones installed extensions offer. */
@Composable
internal fun SourcesScreen(
    state: SourcesState,
    sources: Sources,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    backLabel: String = "Back to Browse",
) {
    val canChoose = state.loaded && !state.unread && state.available
    var settingUp by remember(sources, canChoose) { mutableStateOf<SourceOffer?>(null) }
    var changingKey by remember(sources, canChoose) { mutableStateOf<ConfiguredSource?>(null) }
    SourceList({ RepositoryTitle("Sources") }, backLabel, onBack, state, sources, modifier) {
        if (!state.loaded || state.unread) {
            item(key = "status") {
                Explanation(
                    if (!state.loaded) CHECKING_EXTENSIONS else "Renkan couldn't read its sources. Restart Renkan.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            return@SourceList
        }
        val (ready, blocked) = state.sources.partition { state.available && it.standing == SourceStanding.Ready }
        if (ready.isNotEmpty()) {
            item(key = "search") { Button(onClick = onSearch, modifier = Modifier.repositoryContent()) { Text("Search all sources") } }
            item(key = "configured") { SourceHeading("Your sources") }
            items(ready, key = { "source:${it.id.value}" }) { source ->
                SourceCard(source, sources, onChangeKey = { changingKey = source }, checkingKeyStore = state.checkingKeyStore)
            }
        }
        val groups = blocked.groupBy { if (state.available) it.standing.status else SourceStatus.Unavailable }
        for ((status, label) in listOf(SourceStatus.Unsupported to "Unsupported", SourceStatus.Denied to "Permission denied", SourceStatus.Unavailable to "Unavailable")) {
            val group = groups[status].orEmpty()
            if (group.isEmpty() && (state.available || status != SourceStatus.Unavailable)) continue
            item(key = "status:$status") { SourceHeading(label) }
            if (!state.available) {
                item(key = "check-failed") {
                    Explanation(
                        "Renkan couldn't check its extensions when it started, so no source can be used or set up. Restart Renkan.",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            items(group, key = { "source:${it.id.value}" }) { source ->
                SourceCard(source, sources, onChangeKey = { changingKey = source }, available = state.available, checkingKeyStore = state.checkingKeyStore)
            }
        }
        if (!state.available) return@SourceList
        item(key = "setup") { SourceHeading("Set up a source") }
        item(key = "about") {
            Explanation("A source is a website or your own server, read through an extension you installed. Renkan asks it only when you browse it, open a chapter or check for new ones.")
        }
        if (state.needingUpdate.isNotEmpty()) {
            item(key = "update") {
                val names = state.needingUpdate.joinToString(" and ")
                Explanation("Update $names to set up its sources. The repository lists a newer version than the one you installed. Sources you already set up stay as they are.")
            }
        } else if (state.offers.isEmpty()) {
            item(key = "install") {
                Explanation("A source needs an extension. Install it from an extension repository first. Some extensions need something Renkan doesn't support yet, so they aren't offered here.")
            }
        }
        items(state.offers, key = { "offer:${it.packageName}:${it.sourceId}" }) { offer ->
            SourceRow(offer.label, if (offer.sites == null) "Your server" else "Website", "Set up") { settingUp = offer }
        }
    }
    settingUp?.let { offer ->
        if (offer !in state.offers) {
            SideEffect { settingUp = null }
        } else if (offer.sites != null) {
            WebsiteSetUpDialog(offer, offer.sites, onDismiss = { settingUp = null }) { sites ->
                settingUp = null
                sources.setUpWebsite(offer, sites)
            }
        } else {
            SignInDialog("Set up ${offer.label}", asksAddress = true, confirm = "Set up", onDismiss = { settingUp = null }) { address, key ->
                settingUp = null
                sources.setUp(offer, address, key)
            }
        }
    }
    changingKey?.let { source ->
        if (source !in state.sources) {
            SideEffect { changingKey = null }
            return@let
        }
        SignInDialog("Change the key of ${source.name}", asksAddress = false, confirm = "Change key", onDismiss = { changingKey = null }) { _, key ->
            changingKey = null
            sources.changeKey(source.id, key)
        }
    }
}

/** A screen of one list below its title and the last notice. */
@Composable
internal fun SourceList(
    title: @Composable () -> Unit,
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

@Composable
internal fun SourceHeading(text: String) {
    Text(
        text,
        Modifier.repositoryContent().background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SourceRow(name: String, detail: String, action: String, onClick: (() -> Unit)?) {
    val click = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = action, onClick = onClick)
    Row(
        Modifier.repositoryContent().then(click).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onClick != null) Text(action, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceCard(source: ConfiguredSource, sources: Sources, onChangeKey: () -> Unit, available: Boolean = true, checkingKeyStore: Boolean = false) {
    var reconnecting by remember(sources, source, available) { mutableStateOf(false) }
    val standing = source.standing
    val ready = available && standing == SourceStanding.Ready
    val address = source.website?.run { sites.joinToString { it.address }.ifEmpty { "No sites allowed" } } ?: source.server
    Column(Modifier.repositoryContent()) {
        val browse: (() -> Unit)? = if (ready) { { sources.browse(source.id) } } else null
        SourceRow(source.name, address, "Browse", browse)
        if (available || standing != SourceStanding.ExtensionsUnavailable) {
            standing.explanation()?.let { Text(it, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium) }
        }
        source.website?.let(::refusedSites)?.let {
            Text(it, Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (standing is SourceStanding.KeyStoreUnavailable) TextButton(onClick = sources::checkKeyStore, enabled = !checkingKeyStore) { Text("Check again") }
            if (available && standing is SourceStanding.OtherExtension) TextButton(onClick = { reconnecting = true }) { Text("Use the installed extension…") }
            if (source.website != null) {
                SitesButton(source, sources)
                if (ready) WebsiteSignInButton(source, sources)
                // Signing out needs no key, so it is offered whenever a sign-in may be kept.
                if (source.website.signedIn || source.website.signInUnknown) TextButton(onClick = { sources.signOut(source.id) }) { Text("Sign out") }
            } else if (ready || (available && standing == SourceStanding.KeyMissing)) {
                TextButton(onClick = onChangeKey) { Text("Change key") }
            }
            if (standing == SourceStanding.Off || standing == SourceStanding.OffWithoutExtension) {
                TextButton(onClick = { sources.setEnabled(source.id, true) }) { Text("Turn on") }
            } else if (standing !is SourceStanding.OtherExtension) {
                TextButton(onClick = { sources.setEnabled(source.id, false) }) { Text("Turn off") }
            }
        }
    }
    if (available && reconnecting && standing is SourceStanding.OtherExtension) {
        AlertDialog(
            onDismissRequest = { reconnecting = false },
            title = { Text("Use the installed extension for ${source.name}?") },
            text = {
                Text(
                    "You set this source up with an extension from ${standing.before}. The installed one is from ${standing.address}, signed with ${standing.origin.signer}. " +
                        "It will be able to ask ${if (source.website == null) "${source.server} for anything your key allows" else "the sites you allowed for anything your sign-in allows"}. What you added and read from this source stays.",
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
    SourceStanding.KeyMissing -> "Renkan needs this source's key. Choose Change key to enter it again."
    is SourceStanding.KeyStoreUnavailable -> when (problem) {
        KeyStoreProblem.Locked -> "This device's key store is locked, so Renkan can't read how you sign in to it. Unlock it, and Renkan checks again. Nothing it kept was removed."
        KeyStoreProblem.Denied -> "The system key store refused Renkan, so Renkan can't read how you sign in to it. Check that you're signed in to the same user account as before, then choose Check again. Nothing it kept was removed."
        KeyStoreProblem.Unavailable -> "This device's key store can't be used right now, so Renkan can't read how you sign in to it. Nothing it kept was removed."
        KeyStoreProblem.Unreadable ->
            "Windows can't unlock Renkan's key to your sign-ins. This can happen after a Windows password is reset instead of changed, and it may not be recoverable. Renkan keeps your sign-ins as they are."
    }
    SourceStanding.ExtensionMissing -> "Its extension isn't installed, or the repository it came from is off or removed. Under Extension repositories, turn its repository on or install the extension again."
    SourceStanding.OffWithoutExtension -> "Off, and its extension isn't installed, or the repository it came from is off or removed. Under Extension repositories, turn its repository on or install the extension again. What you added from it stays."
    SourceStanding.ExtensionDamaged -> "The file of its extension is damaged or missing. Install the extension again under Extension repositories."
    SourceStanding.ExtensionUnreadable -> "Renkan couldn't read the file of its extension when it started. Restart Renkan, or install the extension again under Extension repositories."
    SourceStanding.RuntimeUnsupported -> "Its extension uses the Keiyoushi Runtime, which Renkan can't run for reading yet. What you added from it stays."
    SourceStanding.ExtensionsUnavailable -> "Renkan couldn't check its extensions when it started, so it uses none. Restart Renkan."
    is SourceStanding.OtherExtension -> "An extension from another repository or signer is installed. Renkan doesn't use it for this source until you say so."
}

/** Why the library can't ask the source [name] for an edition's pages now, or null when it can. */
internal fun SourceStanding.noteInLibrary(name: String): String? = when (this) {
    SourceStanding.Ready -> null
    SourceStanding.Off -> "$name is off. Turn it on under Sources."
    SourceStanding.OffWithoutExtension -> "$name is off, and its extension isn't installed or its repository is off or removed. See what to do under Sources."
    SourceStanding.KeyMissing -> "Renkan needs the key for $name. Enter it again under Sources."
    is SourceStanding.KeyStoreUnavailable -> when (problem) {
        KeyStoreProblem.Locked -> "This device's key store is locked, so Renkan can't ask $name. Unlock it, and Renkan checks again."
        KeyStoreProblem.Denied -> "The system key store refused Renkan, so Renkan can't ask $name."
        KeyStoreProblem.Unavailable -> "This device's key store can't be used, so Renkan can't ask $name."
        KeyStoreProblem.Unreadable -> "Windows can't unlock Renkan's key to your sign-ins, so Renkan can't ask $name. See what to do under Sources."
    }
    SourceStanding.ExtensionMissing -> "The extension for $name isn't installed, or its repository is off or removed. See what to do under Sources."
    SourceStanding.ExtensionDamaged -> "The extension for $name is damaged or missing. See what to do under Sources."
    SourceStanding.ExtensionUnreadable -> "Renkan couldn't read the extension for $name. See what to do under Sources."
    SourceStanding.RuntimeUnsupported -> "The extension for $name uses the Keiyoushi Runtime, which Renkan can't run for reading yet."
    SourceStanding.ExtensionsUnavailable -> "Renkan couldn't check its extensions when it started, so it can't ask $name. Restart Renkan."
    is SourceStanding.OtherExtension -> "The installed extension isn't the one $name was set up with. Choose whether to use it under Sources."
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
internal fun SourceBrowseScreen(
    browsing: Browsing,
    state: SourcesState,
    sources: Sources,
    onBack: () -> Unit,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit = { _, _ -> },
) {
    val source = state.sources.firstOrNull { it.id == browsing.source }
    if (source == null || !source.standing.mayGoOn || (browsing.connection != null && source.connection != browsing.connection)) {
        SourceList({ RepositoryTitle(source?.name.orEmpty()) }, "Back to sources", onBack, state, sources) {
            item(key = "unavailable") {
                Explanation(source?.standing?.explanation() ?: SourceProblem.Unavailable.explanation(), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        return
    }
    val shown = browsing.query as? SourceQuery.Search
    var search by rememberSaveable { mutableStateOf(shown?.text.orEmpty()) }
    var filtering by rememberSaveable { mutableStateOf(false) }
    var naming by rememberSaveable { mutableStateOf(false) }
    val find = { sources.list(SourceQuery.Search(search.trim(), browsing.filters)) }
    val submit = searching(find)
    backHandler(filtering) { filtering = false }
    val selection = rememberSearchSelection(browsing, search.trim(), filtering)
    val repeatSearch = { query: SourceQuery.Search ->
        filtering = false
        search = query.text
        sources.list(query)
    }
    if (naming && (shown == null || !selection.canSave)) {
        SideEffect { naming = false }
    } else if (naming && shown != null) {
        SaveSearchDialog(shown.text, browsing.saved, onDismiss = { naming = false }) {
            naming = false
            sources.saveSearch(it)
        }
    }
    if (filtering) {
        SourceFiltersScreen(
            browsing, state, sources, onBack = { filtering = false },
            selection = selection, onSave = { naming = true }, onSavedSearch = repeatSearch, backHandler = backHandler,
        ) {
            filtering = false
            find()
        }
        return
    }
    SourceList({ RepositoryTitle(source.name) }, "Back to sources", onBack, state, sources) {
        item(key = "queries") {
            Column(Modifier.repositoryContent(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it.take(MAX_SEARCH_TEXT) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Search this source") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit() }),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = submit) { Text("Search") }
                    FilterChip(browsing.query == SourceQuery.Popular, onClick = { sources.list(SourceQuery.Popular) }, label = { Text("Popular") })
                    if (browsing.offers?.latest != false) {
                        FilterChip(browsing.query == SourceQuery.Latest, onClick = { sources.list(SourceQuery.Latest) }, label = { Text("Latest") })
                    }
                    if (browsing.offers?.filters?.isNotEmpty() == true || browsing.filters.isNotEmpty()) {
                        TextButton(onClick = { filtering = true }) { Text(if (browsing.filters.isEmpty()) "Filters" else "Filters (${browsing.filters.size})") }
                    }
                }
                browsing.offersProblem?.let { FiltersProblem(it, source, sources, showSites = false) }
                SavedSearches(browsing.saved, selection, sources, onSave = { naming = true }, onSearch = repeatSearch)
            }
        }
        // A source may list a title twice. Appending a page keeps both positions stable.
        itemsIndexed(
            browsing.titles,
            key = { index, title -> "title:${source.connection}:$index:${source.id.value}:${title.key}" },
        ) { _, title -> TitleRow(browsing, title, sources) }
        item(key = "end") {
            ListEnd(browsing, source, sources) {
                if (browsing.hasMore) {
                    TextButton(onClick = sources::more) { Text("Show more") }
                } else if (browsing.titles.isEmpty()) {
                    Explanation("Nothing found.")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SavedSearches(
    savedSearches: List<SavedSearch>,
    selection: SearchSelection,
    sources: Sources,
    onSave: (() -> Unit)? = null,
    onSearch: (SourceQuery.Search) -> Unit,
) {
    val current = selection.saved
    if (savedSearches.isNotEmpty()) {
        Text("Saved searches", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (saved in savedSearches) {
                key(saved.id.value) {
                    FilterChip(
                        selected = saved == current,
                        onClick = { onSearch(saved.query) },
                        modifier = Modifier.widthIn(max = 280.dp).heightIn(min = 48.dp),
                        label = { Text(saved.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
    }
    when {
        current != null -> TextButton(onClick = { sources.deleteSearch(current) }) { Text("Delete the saved search “${current.name}”") }
        selection.canSave && onSave != null -> TextButton(onClick = onSave) { Text("Save this search…") }
    }
}

@Composable
private fun SaveSearchDialog(text: String, saved: List<SavedSearch>, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by rememberSaveable(text) { mutableStateOf(text.take(MAX_NAME)) }
    val trimmed = name.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.onPreviewKeyEvent {
            if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            onDismiss()
            true
        },
        title = { Text("Save this search", Modifier.semantics { heading() }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    name, onValueChange = { name = it.take(MAX_NAME) }, label = { Text("Name") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (trimmed.isNotEmpty()) onSave(trimmed) }),
                )
                if (saved.any { it.name == trimmed }) {
                    Text("This replaces the saved search with that name.", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(trimmed) }, enabled = trimmed.isNotEmpty()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private const val MAX_NAME = 200

@Composable
private fun TitleRow(browsing: Browsing, title: ListedTitle, sources: Sources) {
    Row(
        Modifier.repositoryContent().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(role = Role.Button, onClickLabel = "Show chapters") { sources.open(title, browsing.visit) }
            .padding(end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(browsing.source, title.cover, sources, Modifier.size(48.dp, 72.dp), browsing.connection, browsing.visit)
        Text(title.title.ifBlank { title.key }, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * The cover at [address], which [visit] listed, or an empty place while it is asked for and when it cannot be shown. The
 * same address in another visit is another cover.
 */
@Composable
private fun Cover(source: SourceInstanceId, address: String?, sources: Sources, modifier: Modifier, from: Long?, visit: Long) {
    Box(modifier.clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        if (address == null) return@Box
        val cover by key(sources, source, address, from, visit) {
            produceState<ImageBitmap?>(null) { value = sources.cover(source, address, from, visit) }
        }
        cover?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

@Composable
private fun Details(name: String, opened: OpenedTitle, source: ConfiguredSource, from: Long?, visit: Long, sources: Sources) {
    val details = opened.details
    val cover = details.cover ?: opened.title.cover
    Row(
        Modifier.repositoryContent().background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.medium).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (cover != null) Cover(source.id, cover, sources, Modifier.size(96.dp, 144.dp), from, visit)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(source.name, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            details.author?.let { Text("Author: $it", style = MaterialTheme.typography.bodyMedium) }
            details.artist?.takeIf { it != details.author }?.let { Text("Artist: $it", style = MaterialTheme.typography.bodyMedium) }
            details.status?.let { Text(it.label, style = MaterialTheme.typography.labelLarge) }
        }
    }
}

@Composable
private fun Description(text: String) {
    var whole by rememberSaveable(text) { mutableStateOf(false) }
    var clipped by remember(text) { mutableStateOf(false) }
    Column(Modifier.repositoryContent()) {
        if (whole || clipped) {
            TextButton(onClick = { whole = !whole }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (whole) "Show less" else "Show the whole description")
            }
        }
        Text(
            text,
            maxLines = if (whole) Int.MAX_VALUE else SHORT_LINES,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout -> if (!whole) clipped = layout.hasVisualOverflow },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ChapterRow(chapter: RemoteChapterListing, read: () -> Unit) {
    Row(
        Modifier.repositoryContent().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(role = Role.Button, onClickLabel = "Read", onClick = read)
            .heightIn(min = 48.dp).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(chapter.name ?: chapter.number?.let { "Chapter $it" } ?: "Chapter", style = MaterialTheme.typography.titleMedium)
            chapter.translation?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text("Read", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

private const val SHORT_LINES = 5

private val TitleStatus.label: String
    get() = when (this) {
        TitleStatus.Ongoing -> "Ongoing"
        TitleStatus.Completed -> "Completed"
        TitleStatus.Licensed -> "Licensed"
        TitleStatus.PublishingFinished -> "Publishing finished"
        TitleStatus.Cancelled -> "Cancelled"
        TitleStatus.OnHiatus -> "On hiatus"
    }

private data class SiteAnnouncements(
    val lastAnnounced: Set<SiteOrigin> = emptySet(),
    val pinnedMessageCoveredSites: Boolean = false,
    val titleStatus: String? = null,
) {
    // A failure can arrive before its sites. Once it covers a set, allowing those sites
    // must not let the same pinned message swallow the next refusal.
    fun update(asked: Set<SiteOrigin>, message: String?, pinned: Boolean): SiteAnnouncements {
        val newSite = !lastAnnounced.containsAll(asked)
        return SiteAnnouncements(
            lastAnnounced = if (newSite) asked else lastAnnounced,
            pinnedMessageCoveredSites = pinned && (pinnedMessageCoveredSites || asked.isNotEmpty()),
            titleStatus = when {
                asked == lastAnnounced -> titleStatus
                !newSite || message == null || (pinned && !pinnedMessageCoveredSites) -> null
                message == titleStatus -> "The requested sites changed. $message"
                else -> message
            },
        )
    }
}

@Composable
private fun TitleMessages(
    notice: String?,
    opened: OpenedTitle,
    source: ConfiguredSource?,
    unavailable: String?,
    sources: Sources,
    visit: Long,
) {
    val problem = opened.problem.takeUnless { opened.loading }
    val approvalNotice = notice == SourceProblem.OriginNotApproved.explanation()
    val approvalProblem = source != null && opened.problem == SourceProblem.OriginNotApproved
    val separateNotice = approvalNotice || approvalProblem
    val duplicateApproval = approvalNotice && approvalProblem
    // Retrying can replace the opened title with a loading snapshot that has no problem.
    var noticeCovered by remember(notice) { mutableStateOf(false) }
    if (duplicateApproval) SideEffect { noticeCovered = true }
    Column(
        Modifier.repositoryContent().background(MaterialTheme.colorScheme.surface)
            .heightIn(max = 192.dp).verticalScroll(rememberScrollState())
            .semantics(mergeDescendants = true) {
                if (source == null || problem != null || !separateNotice) liveRegion = LiveRegionMode.Polite
            },
    ) {
        if (notice != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val message = when {
                    duplicateApproval && !opened.loading -> Modifier.clearAndSetSemantics {}
                    separateNotice -> Modifier.semantics(mergeDescendants = true) {
                        if (!noticeCovered && !duplicateApproval) liveRegion = LiveRegionMode.Polite
                    }
                    else -> Modifier
                }
                Text(notice, Modifier.weight(1f).then(message))
                TextButton(onClick = sources::dismissNotice, modifier = Modifier.heightIn(min = 48.dp)) { Text("Dismiss") }
            }
        }
        if (source == null) {
            Explanation(unavailable ?: SourceProblem.Unavailable.explanation())
            return@Column
        }
        if (problem != null) {
            SourceMessage(problem, source, sources, "listing chapters", retry = { sources.retry(visit) }, announce = false, showSites = false)
        }
    }
}

/** The chapters of [opened], which can be read at once or added to the library. */
@Composable
internal fun SourceTitleScreen(opened: OpenedTitle, state: SourcesState, sources: Sources, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val browsing = state.browsing
    val configured = state.sources.firstOrNull { it.id == browsing?.source }
    key(browsing?.source, browsing?.connection ?: configured?.connection, opened.title.key) {
        SourceTitleContent(opened, state, configured, sources, onBack, modifier)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceTitleContent(
    opened: OpenedTitle,
    state: SourcesState,
    configured: ConfiguredSource?,
    sources: Sources,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val name = opened.title.title.ifBlank { opened.title.key }
    val browsing = state.browsing
    val visit = browsing?.visit ?: 0L
    val source = configured?.takeIf {
        it.standing.mayGoOn && (browsing?.connection == null || it.connection == browsing.connection)
    }
    val ready = source?.standing == SourceStanding.Ready && state.loaded && state.available && !state.unread
    val pending = state.link?.takeIf { ready && it.agreement.active && state.linkSourceSelection == null }
    val choice = opened.link?.takeIf { it.editionId == pending?.editionId }
    var asking by rememberSaveable(browsing?.source?.value, browsing?.connection, opened.title.key) { mutableStateOf(true) }
    var selectedMatch by remember(sources, source?.id, source?.connection, opened.title.key, ready) { mutableStateOf<EditionId?>(null) }
    var linking by remember(sources, source?.id, source?.connection, pending, choice, opened.title.key) { mutableStateOf(false) }
    fun askBeforeStoring() {
        asking = true
        linking = choice != null
    }
    val problem = opened.problem.takeUnless { opened.loading }
    val refused = source?.website?.let(::refusedSites)
    val asked = source?.website?.asked.orEmpty().toSet()
    val approval = problem == SourceProblem.OriginNotApproved || state.notice == SourceProblem.OriginNotApproved.explanation()
    var previous by remember { mutableStateOf(SiteAnnouncements()) }
    val announcements = previous.update(asked, refused, approval)
    SideEffect { previous = announcements }
    val listState = state.copy(notice = null)
    val backLabel = if (browsing?.titleOnly == true) "Back to the search" else "Back to the list"
    SourceList({
        RepositoryTitle(name, Modifier.semantics {
            announcements.titleStatus?.let {
                liveRegion = LiveRegionMode.Polite
                stateDescription = it
            }
        })
    }, backLabel, onBack, listState, sources, modifier) {
        if (state.notice != null || source == null || problem != null) {
            stickyHeader(key = "messages") {
                TitleMessages(state.notice, opened, source, configured?.standing?.explanation(), sources, visit)
            }
        }
        if (source == null) return@SourceList
        if (refused != null) {
            item(key = "refused-sites") {
                Column(Modifier.repositoryContent()) {
                    Text(refused, style = MaterialTheme.typography.bodyMedium)
                    SitesButton(source, sources)
                }
            }
        }
        val chapters = opened.chapters
        val details = opened.details
        item(key = "details") { Details(name, opened, source, browsing?.connection, visit, sources) }
        item(key = "actions") {
            FlowRow(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (chapters != null) {
                    if (opened.added) {
                        Text("In your library", Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
                    } else {
                        Button(onClick = {
                            askBeforeStoring()
                            sources.add()
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add to library") }
                    }
                    if (choice != null) {
                        Button(onClick = { linking = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Link to ${source.name}") }
                    }
                }
                details.page?.let { page ->
                    val pages = LocalUriHandler.current
                    TextButton(onClick = { runCatching { pages.openUri(page) } }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (source.website == null) "Open its page on your server" else "Open its page on the website")
                    }
                }
            }
        }
        if (pending != null && opened.linkRefusal != null) {
            item(key = "refusal") { LinkRefused(opened.linkRefusal) }
        }
        if (details.genres.isNotEmpty()) {
            item(key = "genres") {
                Text(details.genres.joinToString(), Modifier.repositoryContent(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        details.description?.let { item(key = "description") { Description(it) } }
        if (chapters != null) {
            item(key = "count") { SourceHeading(if (chapters.isEmpty()) "This title has no chapters." else counted(chapters.size, "chapter")) }
            items(chapters, key = { "chapter:${it.key}" }) { chapter ->
                ChapterRow(chapter) {
                    askBeforeStoring()
                    sources.read(chapter.key)
                }
            }
        }
        if (opened.loading) item(key = "loading") { Column(Modifier.repositoryContent()) { Asking() } }
    }
    if (source == null || !ready) return
    if (selectedMatch != null && (choice != null || opened.linkRefusal != null || state.link == null && opened.matches.isEmpty())) {
        SideEffect {
            linking = choice?.editionId == selectedMatch
            selectedMatch = null
        }
    }
    if (pending != null && choice != null && linking) {
        fun current(): Boolean {
            val now = sources.state.value
            return now.link === pending && pending.agreement.active && now.linkSourceSelection == null &&
                now.browsing?.opened === opened && now.browsing.source == source.id && now.browsing.connection == browsing?.connection &&
                now.loaded && now.available && !now.unread && source in now.sources
        }
        LinkSourceDialog(choice, source.name, onConfirm = {
            if (linking && current()) {
                linking = false
                sources.confirmLink()
            }
        }, onCancel = {
            if (linking && current()) {
                linking = false
                sources.cancelLink()
            }
        })
    }
    if (state.link == null && asking && !opened.added && opened.matches.isNotEmpty() && !opened.keepsApart) {
        SourceMatchDialog(
            opened.matches,
            onChoose = {
                selectedMatch = it.editionId
                sources.linkMatch(it.editionId)
            },
            onKeepApart = sources::keepApart,
            onClose = { asking = false },
        )
    }
    if (opened.asksSameTitle) {
        AlertDialog(
            onDismissRequest = sources::declineSameTitle,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add another “$name”?", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    Text("Your library already has an edition with this title. This one is kept apart, with its own chapters and reading progress.")
                }
            },
            confirmButton = { TextButton(onClick = { sources.add(allowSameTitle = true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add anyway") } },
            dismissButton = { TextButton(onClick = sources::declineSameTitle, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
}

/** What each source has for the last search, and a field for another one or for a link to a title. */
@Composable
internal fun SourceSearchScreen(
    found: SearchState<SearchedSource, ListedTitle>,
    state: SourcesState,
    sources: Sources,
    onBack: () -> Unit,
    prefilled: String?,
    onPrefilledTaken: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(found.query) }
    val search = searching { if (state.loaded && text.isNotBlank()) sources.search(text) }
    LaunchedEffect(prefilled) {
        if (prefilled != null) {
            text = prefilled
            onPrefilledTaken()
        }
    }
    LaunchedEffect(sources) { sources.resumeSearch() }
    SourceList({ RepositoryTitle("Search all sources") }, "Back to sources", onBack, state, sources) {
        item(key = "text") {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(MAX_SEARCH_TEXT) },
                modifier = Modifier.repositoryContent(),
                label = { Text("Title, or a link to one") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
            )
        }
        item(key = "search") { Button(onClick = search, modifier = Modifier.repositoryContent(), enabled = state.loaded && text.isNotBlank()) { Text("Search") } }
        if (!state.loaded) {
            item(key = "checking") { Explanation(CHECKING_EXTENSIONS) }
            return@SourceList
        }
        if (found.query.isNotEmpty() && found.sources.isEmpty()) {
            item(key = "none") {
                Explanation(
                    if (linkIn(found.query) == null) "No source can be searched now. Check them under Sources."
                    else "Renkan opens links to a series on a server you set up, and this isn't one.",
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        for (results in found.sources) {
            val source = state.sources.firstOrNull {
                it.id == results.source.id && it.connection == results.source.connection && it.standing.mayGoOn
            } ?: continue
            val group = "${source.connection}:${source.id.value}"
            item(key = "source:$group") { SourceHeading(source.name) }
            itemsIndexed(results.entries, key = { index, title -> "title:$group:$index:${title.key}" }) { _, title ->
                Text(
                    title.title.ifBlank { title.key },
                    Modifier.repositoryContent().clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .clickable(role = Role.Button, onClickLabel = "Show chapters") { sources.openFound(results.source, title) }
                        .heightIn(min = 48.dp).padding(12.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (results.status != PageStatus.Complete || results.entries.isEmpty()) {
                item(key = "end:$group") { FoundEnd(results, source, sources) }
            }
        }
    }
}

/** Runs [search] and puts the keyboard away, which would cover what it finds. */
@Composable
private fun searching(search: () -> Unit): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    return {
        keyboard?.hide()
        search()
    }
}

/** What is known about the next part of [results]. */
@Composable
private fun FoundEnd(results: SourceResults<SearchedSource, ListedTitle>, source: ConfiguredSource, sources: Sources) {
    val name = source.name
    Column(Modifier.repositoryContent()) {
        when (val status = results.status) {
            is PageStatus.Loading -> Asking()
            PageStatus.More -> TextButton(onClick = { sources.searchMore(results.source) }) { Text("Show more from $name") }
            PageStatus.Complete -> Explanation("Nothing found.")
            PageStatus.Unsupported -> Explanation("This source can't be searched.", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            PageStatus.Stopped, PageStatus.Cancelled -> TextButton(onClick = { sources.retrySearch(results.source) }) { Text("Ask $name again") }
            PageStatus.TimedOut, is PageStatus.Failed -> {
                val problem = if (status is PageStatus.Failed) status.cause.sourceProblem() else SourceProblem.TimedOut
                SourceMessage(problem, source, sources, "searching", retryLabel = "Ask $name again", retry = { sources.retrySearch(results.source) })
            }
        }
    }
}

@Composable
internal fun FiltersProblem(problem: SourceProblem, source: ConfiguredSource?, sources: Sources, showSites: Boolean = true) {
    SourceMessage(
        problem, source, sources, "loading filters", prefix = "The filters couldn't be loaded. ",
        retryLabel = "Load the filters again", retry = sources::loadFilters, showSites = showSites,
    )
}

@Composable
private fun SourceMessage(
    problem: SourceProblem,
    source: ConfiguredSource?,
    sources: Sources,
    operation: String,
    prefix: String = "",
    retryLabel: String = "Try again",
    retry: () -> Unit,
    announce: Boolean = true,
    showSites: Boolean = true,
) {
    if (problem != SourceProblem.Cancelled) {
        val message = if (problem == SourceProblem.Unsupported) "This source doesn't support $operation." else prefix + problem.explanation()
        val modifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
        Text(message, color = MaterialTheme.colorScheme.error, modifier = modifier)
    }
    if (source != null) {
        if (problem == SourceProblem.SignInNeeded) WebsiteSignInButton(source, sources)
        if (showSites && problem == SourceProblem.OriginNotApproved && !source.website?.asked.isNullOrEmpty()) SitesButton(source, sources)
    }
    if (problem.canRetry) TextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) { Text(retryLabel) }
}

@Composable
internal fun Asking() {
    Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Spacer(Modifier.size(12.dp))
        Text("Asking the source…", style = MaterialTheme.typography.bodyMedium)
    }
}

/** That more is on its way, why it is not, or [otherwise]. Sites [source] asked for in vain can be allowed here, even when only covers needed them. */
@Composable
private fun ListEnd(browsing: Browsing, source: ConfiguredSource, sources: Sources, otherwise: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.repositoryContent()) {
        when {
            browsing.loading -> Asking()
            browsing.problem != null -> {
                val operation = when (browsing.query) {
                    SourceQuery.Popular -> "listing popular titles"
                    SourceQuery.Latest -> "listing new titles"
                    is SourceQuery.Search -> "this search"
                }
                SourceMessage(browsing.problem, source, sources, operation, retry = { sources.retry(browsing.visit) }, showSites = false)
            }
            else -> otherwise()
        }
        source.website?.let(::refusedSites)?.let { refused ->
            Text(refused, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
            SitesButton(source, sources)
        }
    }
}
