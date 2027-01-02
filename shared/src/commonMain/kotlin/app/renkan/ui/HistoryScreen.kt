package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.LibraryHistoryEntry
import app.renkan.library.storage.ChapterId
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Composable
internal fun History(
    entries: List<LibraryHistoryEntry>,
    heading: Boolean,
    onOpen: (ChapterId) -> Unit,
    modifier: Modifier = Modifier,
    clock: Clock = Clock.System,
    readsSources: Boolean = false,
) {
    val offsetAt = LocalUtcOffset.current
    val days = remember(entries, offsetAt) { entries.groupBy { it.readAt.localDate(offsetAt(it.readAt)) } }
    var now by remember(clock) { mutableStateOf(clock.now()) }
    if (days.isNotEmpty()) LaunchedEffect(clock, entries) {
        while (true) {
            now = clock.now()
            delay(1.minutes)
        }
    }
    val currentOffset = offsetAt(now)
    val today = now.localDate(currentOffset)
    val yesterday = now.previousLocalDate(currentOffset)
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (heading) item(key = "heading") {
            Text(
                "Recently read",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(8.dp).semantics { heading() },
            )
        }
        if (days.isEmpty()) item(key = "empty") {
            Text(
                "Chapters you read appear here.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        for ((date, chapters) in days) {
            item(key = "day-$date", contentType = "day") {
                Text(
                    when (date) {
                        today -> "Today · $date"
                        yesterday -> "Yesterday · $date"
                        else -> date
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(8.dp).semantics { heading() },
                )
            }
            items(chapters, key = { "chapter-${it.chapterId.value}" }, contentType = { "chapter" }) { entry ->
                HistoryRow(entry, now, readsSources, onOpen)
            }
        }
    }
}

@Composable
private fun HistoryRow(entry: LibraryHistoryEntry, now: Instant, readsSources: Boolean, onOpen: (ChapterId) -> Unit) {
    val offsetAt = LocalUtcOffset.current
    val canOpen = entry.canOpen(readsSources)
    val action = if (!canOpen) {
        Modifier.semantics(mergeDescendants = true) {}
    } else {
        Modifier.clickable(role = Role.Button, onClickLabel = "Read") { onOpen(entry.chapterId) }
    }
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).then(action).padding(8.dp)) {
        Text(
            entry.editionName?.let { "${entry.seriesTitle} ($it)" } ?: entry.seriesTitle,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(entry.chapterTitle, style = MaterialTheme.typography.bodyMedium)
        Text(
            buildString {
                append((entry.readAt + offsetAt(entry.readAt)).toString().substringAfter('T').take(5))
                append(" · ")
                append(readAgo(entry.readAt, now, offsetAt, useYesterday = false))
                if (entry.fromBackup) append(" · In the other app")
                when {
                    entry.downloaded && (entry.disconnected || entry.unlisted == true) -> append(" · Downloaded")
                    entry.disconnected -> append(" · Not connected")
                    entry.unlisted == true -> append(" · No longer listed")
                    !canOpen -> append(" · $SOURCES_UNAVAILABLE")
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
