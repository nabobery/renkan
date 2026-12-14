package app.renkan.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.renkan.library.ChapterAvailability
import app.renkan.library.LibraryActivity
import app.renkan.library.LibraryChapter
import app.renkan.library.LibraryEdition
import app.renkan.library.LibraryQuestion
import app.renkan.library.LibraryState
import app.renkan.library.LocalLibrary
import app.renkan.library.storage.ChapterId

private val ExpandedWidth = 600.dp
private val ContentWidth = 720.dp

/** The library. Without [library], as on a platform that cannot choose files yet, it shows the empty state alone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(library: LocalLibrary?, modifier: Modifier = Modifier) {
    val state = library?.state?.collectAsState()?.value ?: LibraryState(loaded = true)
    Scaffold(
        modifier = modifier,
        topBar = { TopAppBar(title = { Text("Library") }) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val contentModifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding)
        when {
            !state.loaded -> Box(contentModifier)
            library == null -> EmptyLibrary(contentModifier) {}
            state.editions.isEmpty() -> EmptyLibrary(contentModifier) {
                AddButtons(library, enabled = state.activity == null && state.writable, centered = true)
                Status(state, library, Modifier.padding(top = 16.dp))
            }
            else -> Chapters(state, library, contentModifier)
        }
    }
    state.question?.let { QuestionDialog(it) }
}

/** Asks the decision the running action waits for. */
@Composable
internal fun QuestionDialog(question: LibraryQuestion) {
    AlertDialog(
        onDismissRequest = { question.answer(false) },
        title = { Text(question.title) },
        text = { Text(question.message) },
        confirmButton = { TextButton(onClick = { question.answer(true) }) { Text(question.confirmLabel) } },
        dismissButton = { TextButton(onClick = { question.answer(false) }) { Text(question.dismissLabel) } },
    )
}

@Composable
private fun EmptyLibrary(modifier: Modifier = Modifier, actions: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        val expanded = maxWidth >= ExpandedWidth
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = rememberVectorPainter(RenkanLogo),
                contentDescription = null,
                modifier = Modifier.size(if (expanded) 128.dp else 96.dp),
            )
            Spacer(Modifier.height(if (expanded) 32.dp else 24.dp))
            Text(
                text = "Your library is empty",
                style = if (expanded) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Manga you add will appear here. Your library stays on this device and works offline.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
            actions()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddButtons(library: LocalLibrary, enabled: Boolean, centered: Boolean, rescan: Boolean = false) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp, if (centered) Alignment.CenterHorizontally else Alignment.Start),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(onClick = library::addFile, enabled = enabled) { Text("Add CBZ file") }
        OutlinedButton(onClick = library::addFolder, enabled = enabled) { Text("Add folder") }
        if (rescan) OutlinedButton(onClick = library::rescan, enabled = enabled) { Text("Rescan") }
    }
}

/** The running action with a way to stop it, or how the last one ended. */
@Composable
private fun Status(state: LibraryState, library: LocalLibrary, modifier: Modifier = Modifier) {
    val activity = state.activity
    if (activity != null) {
        Row(modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.size(12.dp))
            Text(activity.label(), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.size(4.dp))
            TextButton(onClick = library::cancel) { Text("Cancel") }
        }
    } else if (state.notice != null) {
        Text(
            text = state.notice,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun Chapters(state: LibraryState, library: LocalLibrary, modifier: Modifier = Modifier) {
    val idle = state.activity == null && state.writable
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item {
            Column(Modifier.widthIn(max = ContentWidth).fillMaxWidth()) {
                AddButtons(library, enabled = idle, centered = false, rescan = true)
                Status(state, library, Modifier.padding(top = 8.dp))
            }
        }
        items(state.editions, key = { it.id.value }) { edition ->
            Edition(
                edition,
                enabled = idle,
                onOpen = library::openChapter,
                onRelink = library::relink,
                modifier = Modifier.widthIn(max = ContentWidth).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Edition(
    edition: LibraryEdition,
    enabled: Boolean,
    onOpen: (ChapterId) -> Unit,
    onRelink: (ChapterId) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    text = edition.seriesTitle,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() },
                )
                edition.editionName?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            edition.chapters.forEachIndexed { index, chapter ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Chapter(chapter, enabled, onOpen, onRelink)
            }
        }
    }
}

/** A chapter that opens for reading when chosen, with a way to relink it when its file cannot be used. */
@Composable
private fun Chapter(chapter: LibraryChapter, enabled: Boolean, onOpen: (ChapterId) -> Unit, onRelink: (ChapterId) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier
                .weight(1f)
                .clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = "Read") { onOpen(chapter.id) }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(chapter.title, style = MaterialTheme.typography.bodyLarge)
            val needsAttention = chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed
            Text(
                text = chapter.detail(),
                style = MaterialTheme.typography.bodyMedium,
                color = if (needsAttention) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (chapter.availability == ChapterAvailability.Unavailable || chapter.availability == ChapterAvailability.Changed) {
            Spacer(Modifier.size(8.dp))
            OutlinedButton(
                onClick = { onRelink(chapter.id) },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = "Relink ${chapter.title}" },
            ) { Text("Relink") }
        }
    }
}

private fun LibraryChapter.detail(): String = when (availability) {
    ChapterAvailability.Unavailable -> "Can't open the file"
    ChapterAvailability.Changed -> "Pages changed. Rescan to update."
    ChapterAvailability.Ready, ChapterAvailability.Unchecked, ChapterAvailability.Unverified -> buildString {
        append(if (pageCount == 1) "1 page" else "$pageCount pages")
        if (failedPages > 0) append(" · $failedPages can't be shown")
        if (availability == ChapterAvailability.Unverified) append(" · Not fully checked")
        if (read) append(" · Read")
    }
}

internal fun LibraryActivity.label(): String = when (this) {
    LibraryActivity.Adding -> "Adding…"
    LibraryActivity.Checking -> "Checking files…"
    LibraryActivity.Relinking -> "Relinking…"
}
