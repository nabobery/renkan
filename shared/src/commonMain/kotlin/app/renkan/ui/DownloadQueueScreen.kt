// Based on DownloadQueueScreen.kt and DownloadQueueList.kt of Mihon (https://github.com/mihonapp/mihon, commit
// f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan changed them: the screen takes Renkan's queue state and callbacks instead of a ViewModel, shows each
// request's status and counts, and maps moves within a source to positions in the stored queue.

package app.renkan.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.renkan.library.NotificationStatus
import app.renkan.library.downloads.DOWNLOADING_WORDS
import app.renkan.library.downloads.DownloadQueueRow
import app.renkan.library.downloads.DownloadQueueSection
import app.renkan.library.downloads.DownloadQueueState
import app.renkan.library.downloads.Downloads
import app.renkan.library.downloads.words
import app.renkan.library.offline.DownloadQueueStop
import app.renkan.library.storage.DownloadFailure
import app.renkan.library.storage.DownloadRequestId
import app.renkan.library.storage.DownloadState
import app.renkan.library.storage.DownloadStatus

internal const val DOWNLOAD_SECTION_TAG = "download-section"
internal const val DOWNLOAD_ROW_TAG = "download-row"
internal const val NO_DOWNLOADS = "No downloads"

@Composable
internal fun DownloadQueueScreen(
    downloads: Downloads,
    onBack: () -> Unit,
    notificationStatus: NotificationStatus = NotificationStatus.NotApplicable,
    onOpenNotificationSettings: () -> Unit = {},
) {
    val state by downloads.state.collectAsState()
    DownloadQueueScreen(
        state, onBack, downloads::pauseAll, downloads::resumeAll, downloads::cancel, downloads::retry,
        downloads::pause, downloads::moveTo, message = downloads.message.collectAsState().value,
        canRequest = downloads.canRequest,
        dismissMessage = downloads::dismissMessage,
        notificationStatus = notificationStatus,
        onOpenNotificationSettings = onOpenNotificationSettings,
    )
}

private typealias MoveDownload = (DownloadRequestId, DownloadState, Int) -> Unit

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadQueueScreen(
    state: DownloadQueueState,
    onBack: () -> Unit,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onCancel: (DownloadRequestId, DownloadState) -> Unit,
    onRetry: (DownloadRequestId) -> Unit,
    onPause: (DownloadRequestId, DownloadState) -> Unit,
    onMove: MoveDownload,
    modifier: Modifier = Modifier,
    message: String? = null,
    dismissMessage: () -> Unit = {},
    notificationStatus: NotificationStatus = NotificationStatus.NotApplicable,
    onOpenNotificationSettings: () -> Unit = {},
    canRequest: Boolean = true,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Download queue", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (state.rows.isNotEmpty()) CountPill(state.rows.size)
                        }
                    },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = "Back") } },
                )
                if (state.rows.isNotEmpty()) {
                    Text(
                        "${state.queued} queued · ${state.running} running · ${state.pausedCount} paused · ${state.failed} failed" +
                            if (state.waiting > 0) " · ${state.waiting} waiting" else "",
                        Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!canRequest) {
                        Text(SOURCES_UNAVAILABLE, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
                        if (state.canPauseAll) TextButton(onClick = onPauseAll) { Text("Pause all") }
                        if (canRequest && state.canResumeAll) TextButton(onClick = onResumeAll) { Text("Resume all") }
                    }
                }
                state.stopped?.let { reason ->
                    Text(
                        when (reason) {
                            DownloadQueueStop.StorageFull -> "Downloads stopped because the device is full."
                            DownloadQueueStop.StorageUnavailable -> "Downloads stopped because the device could not store the pages."
                            DownloadQueueStop.StatusNotSaved -> "Downloads stopped because Renkan could not save the queue status."
                        },
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (message != null) DownloadMessage(message, dismissMessage)
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val content = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding)
        if (state.rows.isEmpty()) {
            BoxWithConstraints(content) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)) {
                    if (notificationStatus.downloadsOff) NotificationsOffRow(onOpenNotificationSettings)
                    Spacer(Modifier.weight(1f))
                    Text(
                        if (state.loading) "Loading downloads…" else NO_DOWNLOADS,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.weight(1f))
                }
            }
            return@Scaffold
        }
        val list = rememberLazyListState()
        val positions = remember(state) { state.rows.mapIndexed { index, row -> row.key to index }.toMap() }
        LazyColumn(content, state = list) {
            state.sections.forEachIndexed { sectionIndex, section ->
                item(key = section.key) {
                    if (sectionIndex == 0 && notificationStatus.downloadsOff) NotificationsOffRow(onOpenNotificationSettings)
                    SectionHeader(section)
                }
                itemsIndexed(section.rows, key = { _, row -> row.key }) { index, row ->
                    QueueItem(row, index, section, list, positions, onCancel, onRetry.takeIf { canRequest }, onPause, onMove)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NotificationsOffRow(onOpenSettings: () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text("Download notifications are off", style = MaterialTheme.typography.titleSmall)
            Text(
                "Download progress won't show outside the app.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onOpenSettings) { Text("Open settings") }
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
private fun QueueItem(
    row: DownloadQueueRow,
    index: Int,
    section: DownloadQueueSection,
    list: LazyListState,
    positions: Map<String, Int>,
    onCancel: (DownloadRequestId, DownloadState) -> Unit,
    onRetry: ((DownloadRequestId) -> Unit)?,
    onPause: (DownloadRequestId, DownloadState) -> Unit,
    onMove: MoveDownload,
) {
    var drag by remember { mutableFloatStateOf(0f) }
    val dragging by remember { derivedStateOf { drag != 0f } }
    val position = positions.getValue(row.key)
    fun move(target: Int) = onMove(row.id, row.status.state, target)
    Row(
        Modifier.fillMaxWidth().testTag(DOWNLOAD_ROW_TAG).semantics(mergeDescendants = true) {}
            .zIndex(if (dragging) 1f else 0f).graphicsLayer { translationY = drag }
            .background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface)
            .padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (section.rows.size > 1) {
            DragHandle(row, list, section, positions, { drag = it }, ::move)
        } else {
            Box(Modifier.size(16.dp))
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                row.progress?.let {
                    Text("${it.pagesKept}/${it.pages}", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(row.chapter, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            Text(
                if (row.running) DOWNLOADING_WORDS else row.status.words(),
                color = if (row.status is DownloadStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            row.progress?.let { progress ->
                val fraction by animateFloatAsState(progress.pagesKept.toFloat() / progress.pages, label = "progress")
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        QueueItemMenu(
            row, position, positions.size,
            previous = section.rows.getOrNull(index - 1)?.let { positions.getValue(it.key) },
            next = section.rows.getOrNull(index + 1)?.let { positions.getValue(it.key) },
            onCancel, onRetry, onPause, ::move,
        )
    }
}

@Composable
private fun DragHandle(
    row: DownloadQueueRow,
    list: LazyListState,
    section: DownloadQueueSection,
    positions: Map<String, Int>,
    onDrag: (Float) -> Unit,
    move: (Int) -> Unit,
) {
    val currentSection by rememberUpdatedState(section)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentMove by rememberUpdatedState(move)
    Box(
        Modifier.size(48.dp).semantics(mergeDescendants = true) {}.pointerInput(list, positions, row.status.state) {
            var offset = 0f
            try {
                detectVerticalDragGestures(
                    onDragStart = { offset = 0f },
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        offset += amount
                        currentDrag(offset)
                    },
                    onDragCancel = { currentDrag(0f) },
                    onDragEnd = {
                        currentDrag(0f)
                        val visible = list.layoutInfo.visibleItemsInfo
                        val held = visible.firstOrNull { it.key == row.key } ?: return@detectVerticalDragGestures
                        val center = held.offset + held.size / 2 + offset
                        val sectionKeys = currentSection.rows.mapTo(HashSet<Any>()) { it.key }
                        val target = visible.filter { item -> item.key in sectionKeys }
                            .minByOrNull { kotlin.math.abs(it.offset + it.size / 2 - center) }
                        if (target != null && target.key != row.key) currentMove(positions.getValue(target.key as String))
                    },
                )
            } finally {
                currentDrag(0f)
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Icon(DragLines, contentDescription = "Reorder ${row.label}")
    }
}

@Composable
private fun QueueItemMenu(
    row: DownloadQueueRow,
    position: Int,
    size: Int,
    previous: Int?,
    next: Int?,
    onCancel: (DownloadRequestId, DownloadState) -> Unit,
    onRetry: ((DownloadRequestId) -> Unit)?,
    onPause: (DownloadRequestId, DownloadState) -> Unit,
    move: (Int) -> Unit,
) {
    var expanded by remember(row.status.state) { mutableStateOf(false) }
    fun choose(action: () -> Unit) {
        expanded = false
        action()
    }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(MoreActions, contentDescription = "More actions for ${row.label}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (row.canPause) {
                DropdownMenuItem(text = { Text("Pause") }, onClick = { choose { onPause(row.id, row.status.state) } })
            }
            if (onRetry != null && row.status == DownloadStatus.Failed(DownloadFailure.RetriesExhausted)) {
                DropdownMenuItem(text = { Text("Retry") }, onClick = { choose { onRetry(row.id) } })
            }
            if (previous != null) {
                DropdownMenuItem(text = { Text("Move up") }, onClick = { choose { move(previous) } })
            }
            if (next != null) {
                DropdownMenuItem(text = { Text("Move down") }, onClick = { choose { move(next) } })
            }
            if (position > 0 && previous != 0) {
                DropdownMenuItem(text = { Text("Move to top") }, onClick = { choose { move(0) } })
            }
            if (position < size - 1 && next != size - 1) {
                DropdownMenuItem(text = { Text("Move to bottom") }, onClick = { choose { move(size - 1) } })
            }
            DropdownMenuItem(text = { Text("Cancel") }, onClick = { choose { onCancel(row.id, row.status.state) } })
        }
    }
}

private val DownloadQueueRow.label get() = "$title, $chapter from ${source.name}"
private val DownloadQueueSection.key get() = "section-${source.id.value}"
private val DownloadQueueRow.key get() = "download-${id.value}"
