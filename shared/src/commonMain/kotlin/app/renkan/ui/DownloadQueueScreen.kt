// Based on DownloadQueueScreen.kt and DownloadQueueList.kt of Mihon (https://github.com/mihonapp/mihon, commit
// f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan changed them: the screen takes Renkan's queue state and callbacks instead of a ViewModel, shows each
// request's status and offers retry for a failed one, moves pause and resume to the top bar, and leaves out
// reordering, sorting and cancelling a whole series.

package app.renkan.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.library.downloads.DOWNLOADING_WORDS
import app.renkan.library.downloads.DownloadQueueRow
import app.renkan.library.downloads.DownloadQueueSection
import app.renkan.library.downloads.DownloadQueueState
import app.renkan.library.downloads.words
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadStatus

internal const val DOWNLOAD_SECTION_TAG = "download-section"
internal const val DOWNLOAD_ROW_TAG = "download-row"
internal const val NO_DOWNLOADS = "No downloads"

/**
 * The chapters queued to download, grouped by source in queue order. Pausing and resuming act on the whole queue;
 * cancelling and retrying act on one request, and only a failed request can be retried.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadQueueScreen(
    state: DownloadQueueState,
    onBack: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onCancel: (DownloadRequestId) -> Unit,
    onRetry: (DownloadRequestId) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Download queue", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (state.rows.isNotEmpty()) CountPill(state.rows.size)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = "Back") } },
                actions = {
                    if (state.rows.isNotEmpty()) {
                        if (state.paused) {
                            TextButton(onClick = onResumeAll) { Text("Resume all") }
                        } else {
                            TextButton(onClick = onPauseAll) { Text("Pause all") }
                        }
                    }
                },
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        if (state.rows.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
                Text(
                    NO_DOWNLOADS,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().consumeWindowInsets(innerPadding), contentPadding = innerPadding) {
            state.sections.forEach { section ->
                item(key = section.key) { SectionHeader(section) }
                items(section.rows, key = { it.key }) { row -> QueueItem(row, onCancel, onRetry) }
            }
        }
    }
}

@Composable
private fun CountPill(count: Int) {
    Surface(
        modifier = Modifier.padding(start = 8.dp),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text("$count", Modifier.padding(horizontal = 6.dp, vertical = 1.dp), maxLines = 1, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun SectionHeader(section: DownloadQueueSection) {
    Text(
        text = "${section.source.name} (${section.rows.size})",
        modifier = Modifier.fillMaxWidth().testTag(DOWNLOAD_SECTION_TAG).padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun QueueItem(row: DownloadQueueRow, onCancel: (DownloadRequestId) -> Unit, onRetry: (DownloadRequestId) -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag(DOWNLOAD_ROW_TAG).semantics(mergeDescendants = true) {}.padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                row.progress?.let {
                    Text("${it.pagesKept}/${it.pages}", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(row.chapter, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            Text(
                if (row.progress != null) DOWNLOADING_WORDS else row.status.words(),
                color = if (row.status is DownloadStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            row.progress?.let { progress ->
                val fraction by animateFloatAsState(progress.pagesKept.toFloat() / progress.pages, label = "progress")
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        QueueItemMenu(row, onCancel, onRetry)
    }
}

@Composable
private fun QueueItemMenu(row: DownloadQueueRow, onCancel: (DownloadRequestId) -> Unit, onRetry: (DownloadRequestId) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val close = { expanded = false }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(MoreActions, contentDescription = "More actions for ${row.title}, ${row.chapter} from ${row.source.name}") }
        DropdownMenu(expanded = expanded, onDismissRequest = close) {
            if (row.status is DownloadStatus.Failed) {
                DropdownMenuItem(
                    text = { Text("Retry") },
                    onClick = {
                        close()
                        onRetry(row.id)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("Cancel") },
                onClick = {
                    close()
                    onCancel(row.id)
                },
            )
        }
    }
}

private val DownloadQueueSection.key get() = "section-${source.id.value}"
private val DownloadQueueRow.key get() = "download-${id.value}"
