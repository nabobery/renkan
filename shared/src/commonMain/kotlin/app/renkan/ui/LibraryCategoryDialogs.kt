// Based on CategoryScreen.kt, components/CategoryListItem.kt and components/CategoryDialogs.kt
// under app/src/main/java/eu/kanade/presentation/category/ in Mihon and Komikku.
// Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// Licensed under the Apache License, Version 2.0.
// Renkan uses its own name comparison, separate visibility actions and immediate membership changes.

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.CategoryId

internal val LibraryActionSize = Modifier.heightIn(min = 48.dp)

@Composable
internal fun ManageCategoriesDialog(categories: List<LibraryCategory>, library: LocalLibrary, onDialog: (LibraryDialog?) -> Unit) {
    var naming by remember { mutableStateOf<Naming?>(null) }
    var returnTo by remember { mutableStateOf<Naming?>(null) }
    val list = rememberLazyListState()
    val open = naming
    val renamed = (open as? Naming.Rename)?.let { rename -> categories.firstOrNull { it.id == rename.categoryId } }
    if (open == Naming.Add || renamed != null) {
        CategoryNameDialog(renamed, categories, library) {
            naming = null
            returnTo = open
        }
        return
    }
    if (open != null) SideEffect {
        naming = null
        returnTo = Naming.Add
    }
    val focusTarget = returnTo?.let { target ->
        if (target is Naming.Rename && categories.none { it.id == target.categoryId }) Naming.Add else target
    }
    val renameTarget = focusTarget as? Naming.Rename
    AlertDialog(
        onDismissRequest = { onDialog(null) },
        title = { Text("Categories") },
        text = {
            // The list keeps the layout it had before the name dialog opened until it is placed again.
            var placed by remember { mutableStateOf(false) }
            var scrolled by remember(renameTarget) { mutableStateOf(false) }
            if (renameTarget != null && placed && !scrolled) LaunchedEffect(renameTarget, list) {
                val info = list.layoutInfo
                val shown = info.visibleItemsInfo.any {
                    it.key == renameTarget.categoryId.value && it.offset >= info.viewportStartOffset && it.offset + it.size <= info.viewportEndOffset
                }
                val index = categories.indexOfFirst { it.id == renameTarget.categoryId }
                if (!shown && index >= 0) list.scrollToItem(index)
                scrolled = true
            }
            LazyColumn(state = list, modifier = Modifier.onPlaced { placed = true }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(categories, key = { it.id.value }) { category ->
                    CategoryRow(
                        category, library, onDialog,
                        // Focus goes back once; another action in the dialog abandons it.
                        returnFocus = scrolled && focusTarget == Naming.Rename(category.id),
                        onFocusReturned = { returnTo = null },
                        onAction = { returnTo = null },
                        onRename = {
                            returnTo = null
                            naming = Naming.Rename(category.id)
                        },
                    )
                }
                item {
                    Text(
                        if (categories.isEmpty()) "Add a category to group editions in your library."
                        else "Hidden titles stay out of All and Favorites. Show hidden categories includes them in Recently read. " +
                            "Choose a hidden category to see its imported titles.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = { onDialog(null) }) { Text("Done") } },
        dismissButton = {
            val focus = remember { FocusRequester() }
            if (focusTarget == Naming.Add) LaunchedEffect(focus) {
                focus.requestFocus()
                returnTo = null
            }
            TextButton(
                modifier = LibraryActionSize.focusRequester(focus),
                onClick = {
                    returnTo = null
                    naming = Naming.Add
                },
            ) { Text("Add category") }
        },
    )
}

/** The button that opened the name dialog, which takes focus back when the dialog closes. */
private sealed interface Naming {
    data object Add : Naming

    data class Rename(val categoryId: CategoryId) : Naming
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryRow(
    category: LibraryCategory,
    library: LocalLibrary,
    onDialog: (LibraryDialog?) -> Unit,
    returnFocus: Boolean,
    onFocusReturned: () -> Unit,
    onAction: () -> Unit,
    onRename: () -> Unit,
) {
    val visibility = if (category.hidden) "Unhide" else "Hide"
    val renameFocus = remember { FocusRequester() }
    if (returnFocus) LaunchedEffect(renameFocus) {
        renameFocus.requestFocus()
        onFocusReturned()
    }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Text(
            category.name,
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(12.dp),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        FlowRow {
            TextButton(
                onClick = onRename,
                modifier = LibraryActionSize.focusRequester(renameFocus).semantics { contentDescription = "Rename ${category.name}" },
            ) { Text("Rename") }
            TextButton(
                onClick = {
                    onAction()
                    if (category.hidden) onDialog(LibraryDialog.ChangeCategory(category.id, delete = false))
                    else library.hideCategory(category.id)
                },
                modifier = LibraryActionSize.semantics { contentDescription = "$visibility ${category.name}" },
            ) { Text(visibility) }
            TextButton(
                onClick = {
                    onAction()
                    onDialog(LibraryDialog.ChangeCategory(category.id, delete = true))
                },
                modifier = LibraryActionSize.semantics { contentDescription = "Delete ${category.name}" },
            ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun CategoryNameDialog(category: LibraryCategory?, categories: List<LibraryCategory>, library: LocalLibrary, onDone: () -> Unit) {
    var name by remember(category) { mutableStateOf(category?.name.orEmpty()) }
    val taken = categories.nameTaken(name, except = category?.id)
    val valid = name.isNotBlank() && !taken && name.trim() != category?.name
    val action = if (category == null) "Add" else "Rename"
    val focus = remember { FocusRequester() }
    val save = {
        if (valid) {
            val saved = if (library is DialogActions) {
                library.saveCategory(category?.id, name)
            } else {
                if (category == null) library.createCategory(name) else library.renameCategory(category.id, name)
                true
            }
            if (saved) onDone()
        }
    }
    AlertDialog(
        onDismissRequest = onDone,
        modifier = Modifier.onPreviewKeyEvent {
            if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            onDone()
            true
        },
        title = { Text("$action category") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    isError = taken,
                    supportingText = { Text(if (taken) NAME_TAKEN else "Required") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            LaunchedEffect(focus) { focus.requestFocus() }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = save, enabled = valid) { Text(action) } },
        dismissButton = { TextButton(modifier = LibraryActionSize, onClick = onDone) { Text("Cancel") } },
    )
}

/** A dialog title that names an edition or category, cut short so a long name leaves room for the dialog. */
@Composable
private fun NamingTitle(text: String) {
    Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** The categories [edition] belongs to, each switched on or off at once. */
@Composable
internal fun EditionCategoriesDialog(edition: LibraryEdition, categories: List<LibraryCategory>, library: LocalLibrary, onDone: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDone,
        title = { NamingTitle("Categories for ${edition.label()}") },
        text = {
            LazyColumn {
                if (categories.isEmpty()) item {
                    Text(
                        "No categories yet. To create one, open Categories from the Library menu or the top of the library.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                items(categories, key = { it.id.value }) { category ->
                    val member = category.id in edition.categories
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(value = member, role = Role.Checkbox) { library.setCategoryMember(edition.id, category.id, it) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = member, onCheckedChange = null)
                        Spacer(Modifier.size(8.dp))
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Text(category.name, style = MaterialTheme.typography.titleMedium)
                            if (category.hidden) {
                                Text("Hidden", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = onDone) { Text("Done") } },
    )
}

/** Editions taken out of the library, which keep their files, access and reading data until restored. */
@Composable
internal fun RemovedDialog(state: LibraryState, enabled: Boolean, library: LocalLibrary, onDone: () -> Unit) {
    var reveal by remember { mutableStateOf(false) }
    val hidden = state.categories.filter { it.hidden }.mapTo(mutableSetOf()) { it.id }
    val visible = state.removed.filterNot { edition -> edition.categories.any { it in hidden } }
    val removed = if (reveal) state.removed else visible
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Removed from library") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (visible.size != state.removed.size) item {
                    Text("${state.removed.size - visible.size} hidden", style = MaterialTheme.typography.titleMedium)
                    TextButton(modifier = LibraryActionSize, onClick = { reveal = !reveal }) { Text(if (reveal) "Hide titles" else "Show hidden titles") }
                }
                item {
                    Text(
                        if (state.removed.isEmpty()) "Nothing is removed." else state.removed.whatIsKept(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                items(removed, key = { it.id.value }) { edition ->
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
                            Text(edition.label(), style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (edition.chapters.size == 1) "1 chapter" else "${edition.chapters.size} chapters",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { library.restoreEdition(edition.id) },
                            enabled = enabled,
                            modifier = LibraryActionSize.align(Alignment.End).semantics { contentDescription = "Restore ${edition.label()}" },
                        ) { Text("Restore") }
                    }
                }
            }
        },
        confirmButton = { TextButton(modifier = LibraryActionSize, onClick = onDone) { Text("Close") } },
    )
}

private fun List<LibraryEdition>.whatIsKept(): String = when {
    any { it.importedFrom != null } ->
        "Renkan keeps the chapters and reading data. Any local files and source connections stay as they are."
    none { it.fromSource } ->
        "Files stay on this device. Renkan keeps access to them and their reading data, so you can restore these editions."
    all { it.fromSource } -> "Renkan keeps their reading data, so you can restore these editions. Nothing changes at their sources."
    else -> "Files you added stay on this device, and Renkan keeps access to them. Nothing changes at the source of other editions. " +
        "Renkan keeps the reading data of all of them, so you can restore these editions."
}

private const val NAME_TAKEN = "A category with this name already exists."

/**
 * Whether another category than [except] already has [name], ignoring surrounding spaces and the
 * case of ASCII letters, as the library compares names.
 */
private fun List<LibraryCategory>.nameTaken(name: String, except: CategoryId? = null): Boolean {
    val wanted = name.trim().asciiFolded()
    return wanted.isNotEmpty() && any { it.id != except && it.name.asciiFolded() == wanted }
}

private fun String.asciiFolded(): String = map { if (it in 'A'..'Z') it + 32 else it }.joinToString("")
