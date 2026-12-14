package app.renkan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import app.renkan.reader.ChapterReader
import app.renkan.reader.ReaderView
import app.renkan.reader.VisiblePage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A chapter as one column of pages. Dragging, the mouse wheel and the Page Up, Page Down, Space and
 * arrow keys move through it, and the back button or Escape returns to the library.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(reader: ChapterReader, onBack: () -> Unit, modifier: Modifier = Modifier) {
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
                is ReaderView.Failed -> Message(current.message, Modifier.align(Alignment.Center))
                is ReaderView.Showing -> current.notice?.let { notice ->
                    Surface(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 560.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.inverseSurface,
                    ) {
                        Text(
                            text = notice,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        }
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
