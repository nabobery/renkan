package app.renkan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.renkan.library.LibraryActivity
import app.renkan.reader.ChapterReader
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import app.renkan.reader.VisiblePage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * What the library offers while a chapter is open: the [activity] it runs, which [onCancel] stops,
 * and the [onRescan] and [onRelink] that a problem with the chapter can call for while [enabled].
 */
class ReaderLibraryActions(
    val activity: LibraryActivity?,
    val enabled: Boolean,
    val onRescan: () -> Unit,
    val onRelink: () -> Unit,
    val onCancel: () -> Unit,
)

/**
 * A chapter as one column of pages. Dragging, the mouse wheel and the Page Up, Page Down, Space and
 * arrow keys move through it, and the back button or Escape returns to the library. Problems with
 * the chapter, wherever its pages are, offer what can be done about them, with [library] for the
 * actions the library takes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(reader: ChapterReader, onBack: () -> Unit, modifier: Modifier = Modifier, library: ReaderLibraryActions? = null) {
    val view by reader.view.collectAsState()
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(reader.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = "Back to library") }
                },
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            Pages(reader, view as? ReaderView.Showing, onBack)
            when (val current = view) {
                ReaderView.Opening -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                is ReaderView.Failed -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Message(current.message)
                    Actions(current.actions, reader, library)
                }
                is ReaderView.Showing -> Unit
            }
            val shown = view as? ReaderView.Showing
            Column(
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                shown?.problem?.let { Problem(it, reader, library) }
                shown?.notice?.let { Bar { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
                library?.activity?.let { activity ->
                    Bar {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.inverseOnSurface, strokeWidth = 2.dp)
                            Spacer(Modifier.size(12.dp))
                            Text(activity.label(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            TextButton(onClick = library.onCancel) { Text("Cancel", color = MaterialTheme.colorScheme.inversePrimary) }
                        }
                    }
                }
            }
        }
    }
}

/** Pages of the chapter that cannot be shown, wherever they are, and what can be done about them. */
@Composable
private fun Problem(problem: ReaderProblem, reader: ChapterReader, library: ReaderLibraryActions?) {
    Bar {
        Column {
            Text(problem.message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Actions(problem.actions, reader, library, inverse = true)
        }
    }
}

/** Buttons for [actions]: Retry asks [reader], and Rescan and Relink ask [library] when there is one. */
@Composable
private fun Actions(actions: Set<ReaderAction>, reader: ChapterReader, library: ReaderLibraryActions?, inverse: Boolean = false) {
    val color = if (inverse) MaterialTheme.colorScheme.inversePrimary else MaterialTheme.colorScheme.primary
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (ReaderAction.Retry in actions) TextButton(onClick = reader::retry) { Text("Retry", color = color) }
        if (library != null && ReaderAction.Rescan in actions) {
            TextButton(onClick = library.onRescan, enabled = library.enabled) { Text("Rescan", color = if (library.enabled) color else color.copy(alpha = 0.5f)) }
        }
        if (library != null && ReaderAction.Relink in actions) {
            TextButton(onClick = library.onRelink, enabled = library.enabled) { Text("Relink", color = if (library.enabled) color else color.copy(alpha = 0.5f)) }
        }
    }
}

@Composable
private fun Bar(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
    ) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) { content() }
    }
}

/** The area pages are drawn in. It reports its size to [reader] and passes the person's scrolling to it. */
@Composable
private fun Pages(reader: ChapterReader, shown: ReaderView.Showing?, onBack: () -> Unit) {
    // Reversed, so a positive delta moves towards the end of the chapter, as in a vertical scroll.
    val scrolling = rememberScrollableState { delta -> reader.scrollBy(delta) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(scrolling) {
        snapshotFlow { scrolling.isScrollInProgress }.collect { inProgress -> if (!inProgress) reader.settle() }
    }
    LaunchedEffect(focus) { focus.requestFocus() }
    val viewHeight = remember { mutableIntStateOf(0) }
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .onSizeChanged {
                viewHeight.intValue = it.height
                reader.setViewport(it.width, it.height)
            }
            .scrollable(scrolling, Orientation.Vertical, reverseDirection = true)
            .focusRequester(focus)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val height = viewHeight.intValue
                val step = when (event.key) {
                    Key.PageDown, Key.Spacebar -> height * 0.9f
                    Key.PageUp -> -height * 0.9f
                    Key.DirectionDown -> height * 0.1f
                    Key.DirectionUp -> -height * 0.1f
                    Key.Escape -> {
                        onBack()
                        return@onKeyEvent true
                    }
                    else -> return@onKeyEvent false
                }
                reader.scrollBy(step)
                reader.settle()
                true
            }
            .focusable(),
    ) {
        val pages = shown?.pages.orEmpty()
        Canvas(Modifier.fillMaxSize()) {
            val width = size.width.roundToInt()
            for (page in pages) {
                for (tile in page.tiles) {
                    val top = floor(page.top + tile.top)
                    val bottom = ceil(page.top + tile.top + tile.height)
                    drawImage(
                        image = tile.image,
                        dstOffset = IntOffset(0, top.toInt()),
                        dstSize = IntSize(width, (bottom - top).toInt()),
                        filterQuality = FilterQuality.Medium,
                    )
                }
            }
            shown?.let { reader.drawn(it.frame) }
        }
        val density = LocalDensity.current
        for (page in pages) {
            val top = maxOf(page.top, 0f)
            val bottom = minOf(page.top + page.height, viewHeight.intValue.toFloat())
            if (bottom <= top) continue
            PageLabel(page, Modifier.offset { IntOffset(0, top.roundToInt()) }.height(with(density) { (bottom - top).toDp() }))
        }
    }
}

/** Names the visible part of a page for accessibility, and shows there why it cannot be shown or that it is still loading. */
@Composable
private fun PageLabel(page: VisiblePage, modifier: Modifier) {
    Box(
        modifier.fillMaxWidth().semantics { contentDescription = "Page ${page.number}" },
        contentAlignment = Alignment.Center,
    ) {
        when {
            page.failure != null -> Message(page.failure, Modifier.padding(24.dp))
            page.tiles.isEmpty() -> CircularProgressIndicator()
        }
    }
}

@Composable
private fun Message(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        textAlign = TextAlign.Center,
        modifier = modifier.widthIn(max = 420.dp).padding(24.dp),
    )
}

private val BackArrow: ImageVector by lazy {
    ImageVector.Builder(name = "BackArrow", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            pathData = addPathNodes("M20 12H5M11 5L4 12L11 19"),
            stroke = SolidColor(androidx.compose.ui.graphics.Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        .build()
}
