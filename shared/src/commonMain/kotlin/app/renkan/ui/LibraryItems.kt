package app.renkan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.renkan.library.ChapterDownload
import app.renkan.library.LibraryEdition

@Composable
internal fun LibraryLayoutButton(grid: Boolean, focus: FocusRequester, modifier: Modifier, onClick: () -> Unit) {
    val keepFocus = Modifier.pointerInput(focus) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (focus.saveFocusedChild()) {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
                focus.restoreFocusedChild()
            }
        }
    }
    IconButton(onClick, modifier.size(48.dp).then(keepFocus)) {
        if (grid) Icon(ListIcon, contentDescription = "Show as list")
        else Icon(GridIcon, contentDescription = "Show as grid")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryItem(
    edition: LibraryEdition,
    grid: Boolean,
    isSelected: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val downloaded = remember(edition.chapters) { edition.chapters.count { it.download == ChapterDownload.Complete } }
    Column(
        modifier.fillMaxWidth().padding(top = 12.dp)
            .clip(MaterialTheme.shapes.large)
            .background(if (isSelected) colors.secondaryContainer else colors.surfaceContainerLow)
            .heightIn(min = 48.dp)
            .semantics { selected = isSelected }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Open edition", onClick = onOpen)
            .padding(16.dp),
    ) {
        if (grid) Icon(BookIcon, contentDescription = null, tint = colors.primary, modifier = Modifier.padding(bottom = 8.dp))
        Text(
            edition.seriesTitle,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
            maxLines = if (grid) 3 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
        edition.editionName?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
            Text(edition.chapterCount(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (edition.favorite) Text("Favorite", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            if (downloaded > 0) Text("$downloaded downloaded", style = MaterialTheme.typography.labelMedium, color = colors.tertiary)
        }
    }
}

private fun libraryIcon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black)).build()

private val GridIcon = libraryIcon("Grid", "M3 3h8v8H3zM13 3h8v8h-8zM3 13h8v8H3zM13 13h8v8h-8z")
private val ListIcon = libraryIcon("List", "M3 4h18v4H3zM3 10h18v4H3zM3 16h18v4H3z")
private val BookIcon = libraryIcon("Book", "M7 2h5v9l3-2 3 2V2h2v16H7a1 1 0 0 0 0 2h13v2H7a3 3 0 0 1-3-3V5a3 3 0 0 1 3-3zM14 2h2v5l-1-.6-1 .6z")
