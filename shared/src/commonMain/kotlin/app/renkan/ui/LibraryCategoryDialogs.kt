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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import app.renkan.library.isHidden
import app.renkan.library.storage.CategoryId

/** Creates categories, and renames, hides, shows and deletes them. */
@Composable
internal fun ManageCategoriesDialog(categories: List<LibraryCategory>, library: LocalLibrary, onDialog: (LibraryDialog?) -> Unit) {
    var name by remember { mutableStateOf("") }
    val taken = categories.nameTaken(name)
    val add = {
        if (name.isNotBlank() && !taken) {
            library.createCategory(name)
            name = ""
        }
    }
    AlertDialog(
        onDismissRequest = { onDialog(null) },
        title = { Text("Categories") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Group editions into categories. Editions in a hidden category are left out of All, Favorites and " +
                        "Recently read. Choose a hidden category to see imported titles there. Show hidden categories " +
                        "includes hidden titles in Recently read.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                categories.forEach { category ->
                    CategoryRow(category, library, onDialog)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("New category") },
                        isError = taken,
                        supportingText = if (taken) ({ Text(NAME_TAKEN) }) else null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { add() }),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.size(8.dp))
                    TextButton(onClick = add, enabled = name.isNotBlank() && !taken) { Text("Add") }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDialog(null) }) { Text("Done") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryRow(category: LibraryCategory, library: LocalLibrary, onDialog: (LibraryDialog?) -> Unit) {
    Column {
        Text(category.name, style = MaterialTheme.typography.titleSmall)
        FlowRow(verticalArrangement = Arrangement.Center) {
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .toggleable(value = category.hidden, role = Role.Checkbox) { hidden ->
                        if (hidden) library.hideCategory(category.id) else onDialog(LibraryDialog.ChangeCategory(category.id, delete = false))
                    }
                    .semantics { contentDescription = "Hide ${category.name}" }
                    .padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = category.hidden, onCheckedChange = null)
                Spacer(Modifier.size(4.dp))
                Text("Hidden")
            }
            TextButton(
                onClick = { onDialog(LibraryDialog.RenameCategory(category.id)) },
                modifier = Modifier.semantics { contentDescription = "Rename ${category.name}" },
            ) { Text("Rename") }
            TextButton(
                onClick = { onDialog(LibraryDialog.ChangeCategory(category.id, delete = true)) },
                modifier = Modifier.semantics { contentDescription = "Delete ${category.name}" },
            ) { Text("Delete") }
        }
    }
}

@Composable
internal fun RenameCategoryDialog(category: LibraryCategory, categories: List<LibraryCategory>, library: LocalLibrary, onDone: () -> Unit) {
    var name by remember(category.id) { mutableStateOf(category.name) }
    val taken = categories.nameTaken(name, except = category.id)
    val focus = remember { FocusRequester() }
    val rename = {
        if (name.isNotBlank() && !taken) {
            library.renameCategory(category.id, name)
            onDone()
        }
    }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Rename category") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                isError = taken,
                supportingText = if (taken) ({ Text(NAME_TAKEN) }) else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { rename() }),
                modifier = Modifier.focusRequester(focus),
            )
            LaunchedEffect(focus) { focus.requestFocus() }
        },
        confirmButton = { TextButton(onClick = rename, enabled = name.isNotBlank() && !taken) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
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
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (categories.isEmpty()) {
                    Text(
                        "No categories yet. To create one, open Categories from the Library menu or the top of the library.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                categories.forEach { category ->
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
                        Text(if (category.hidden) "${category.name} (hidden)" else category.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}

/** Editions taken out of the library, which keep their files, access and reading data until restored. */
@Composable
internal fun RemovedDialog(state: LibraryState, enabled: Boolean, library: LocalLibrary, onDone: () -> Unit) {
    var reveal by remember { mutableStateOf(false) }
    val visible = state.removed.filterNot { it.importedFrom != null && state.isHidden(it) }
    val removed = if (reveal) state.removed else visible
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Removed from library") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    state.removed.whatIsKept(),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (visible.size != state.removed.size) {
                    Text("${state.removed.size - visible.size} hidden")
                    TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide titles" else "Show hidden titles") }
                }
                if (state.removed.isEmpty()) Text("Nothing is removed.", style = MaterialTheme.typography.bodyMedium)
                removed.forEach { edition ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(edition.label(), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (edition.chapters.size == 1) "1 chapter" else "${edition.chapters.size} chapters",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { library.restoreEdition(edition.id) },
                            enabled = enabled,
                            modifier = Modifier.semantics { contentDescription = "Restore ${edition.label()}" },
                        ) { Text("Restore") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Close") } },
    )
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
