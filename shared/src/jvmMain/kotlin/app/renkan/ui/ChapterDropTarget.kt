package app.renkan.ui

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.access.ChapterDrops

/**
 * Accepts files and folders dropped anywhere on [content] and adds them through [drops]. A refused drop
 * says why in a bar at the bottom until it is dismissed. [onDropped] runs after every drop, so the
 * window can take focus back for the library.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ChapterDropTarget(drops: ChapterDrops, onDropped: () -> Unit = {}, content: @Composable () -> Unit) {
    val target = remember(drops, onDropped) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean = drops.drop(event.awtTransferable).also { onDropped() }
        }
    }
    val state by drops.state.collectAsState()
    Box(Modifier.fillMaxSize().dragAndDropTarget(shouldStartDragAndDrop = { true }, target = target)) {
        content()
        state.refusal?.let { message ->
            Box(Modifier.align(Alignment.BottomCenter)) { RenkanTheme { DropRefusal(message, drops::dismiss) } }
        }
    }
}

@Composable
private fun DropRefusal(message: String, dismiss: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = dismiss) { Text("Dismiss", color = MaterialTheme.colorScheme.inversePrimary) }
        }
    }
}
