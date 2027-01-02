// Based on Mihon's app/src/main/java/eu/kanade/presentation/reader/ (https://github.com/mihonapp/mihon,
// commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan changed appbars/ReaderAppBars.kt, appbars/ReaderTopBar.kt, appbars/ReaderBottomBar.kt,
// ReaderPageIndicator.kt and settings/ReaderSettingsDialog.kt to keep chapter controls and visible
// page numbers together and offer layout and direction in a sheet over Renkan's reader.

package app.renkan.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.renkan.library.LibraryActivity
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.reader.ChapterReader
import app.renkan.reader.PageTurn
import app.renkan.reader.ReaderAction
import app.renkan.reader.ReaderProblem
import app.renkan.reader.ReaderView
import app.renkan.reader.VisiblePage
import app.renkan.reader.drawnColumns
import app.renkan.reader.drawnRows
import app.renkan.reader.snapEdge
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the library offers while a chapter is open: the [activity] it runs, which [onCancel] stops,
 * and the [onRescan] and [onRelink] that a problem with the chapter can call for while [enabled].
 * [onPreviousChapter] and [onNextChapter] open the chapters before and after it, and are null when
 * there is none. [questionOpen] is true while the library asks something in a dialog.
 */
class ReaderLibraryActions(
    val activity: LibraryActivity?,
    val enabled: Boolean,
    val onRescan: () -> Unit,
    val onRelink: () -> Unit,
    val onCancel: () -> Unit,
    val onPreviousChapter: (() -> Unit)? = null,
    val onNextChapter: (() -> Unit)? = null,
    val questionOpen: Boolean = false,
    val onUseNewPages: () -> Unit = {},
    val onDownloadAgain: () -> Unit = {},
    /** **Download again** of this chapter is being asked for, so it isn't offered again until it ends. */
    val downloadingAgain: Boolean = false,
    /** What came of the last **Download again** of this chapter. */
    val downloadAgainOutcome: String? = null,
    val readsSources: Boolean = true,
    val fromSource: Boolean = false,
)

/**
 * A chapter as one column of pages, or a page or two at a time, as chosen from the Reading mode
 * sheet, with buttons for the previous and next chapter. In a column, dragging, the mouse wheel and
 * the Page Up, Page Down, Space and arrow keys move through it. A page at a time turns with a tap
 * on the outer thirds, a swipe, a notch of the mouse wheel, Page Up, Page Down, Space, and the arrow
 * keys the way the pages are read; turning past either end opens the neighbouring chapter. The
 * back button or Escape returns to the library. Problems with the chapter, wherever its pages are,
 * offer what can be done about them, with [library] for the actions the library takes. The end of a
 * chapter that does not count as read by itself offers **Mark as read** over the pages until the
 * person dismisses it or leaves the end. The start of an unread chapter that another app stopped in
 * also offers to go near that page, unless **Mark as read** offers itself instead. The pages keep
 * the keyboard after every button, sheet and dialog.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(reader: ChapterReader, onBack: () -> Unit, modifier: Modifier = Modifier, library: ReaderLibraryActions? = null) {
    val view by reader.view.collectAsState()
    val focus = remember { FocusRequester() }
    val viewHeight = remember { mutableIntStateOf(0) }
    val shown = view as? ReaderView.Showing
    val questionOpen = library?.questionOpen == true
    var modeOpen by remember(questionOpen, shown != null) { mutableStateOf(false) }
    val turn: (Boolean) -> Unit = { forward ->
        when (reader.turn(forward)) {
            PageTurn.PastEnd -> library?.onNextChapter?.invoke()
            PageTurn.PastStart -> library?.onPreviousChapter?.invoke()
            else -> Unit
        }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            val mirrored = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Modifier.scale(-1f, 1f) else Modifier
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp)),
                title = { ReaderTitle(reader.title, shown?.pages?.pageNumbers(viewHeight.intValue)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(BackArrow, contentDescription = "Back to library", modifier = mirrored) }
                },
                actions = {
                    if (library != null) {
                        val localOnly = library.fromSource && !library.readsSources
                        if (!localOnly || library.onPreviousChapter != null) {
                            IconButton(onClick = { library.onPreviousChapter?.invoke(); focus.requestFocus() }, enabled = library.onPreviousChapter != null) {
                                Icon(PreviousChapter, contentDescription = "Previous chapter", modifier = mirrored)
                            }
                        }
                        if (!localOnly || library.onNextChapter != null) {
                            IconButton(onClick = { library.onNextChapter?.invoke(); focus.requestFocus() }, enabled = library.onNextChapter != null) {
                                Icon(NextChapter, contentDescription = "Next chapter", modifier = mirrored)
                            }
                        }
                    }
                    if (shown != null) {
                        IconButton(onClick = { modeOpen = true }, enabled = !questionOpen) {
                            Icon(ReadingModeIcon, contentDescription = "Reading mode")
                        }
                    }
                },
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val overlayScroll = rememberScrollState()
        ReaderViewport(
            reader, shown?.hides ?: 0, shown?.hidden == true,
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) { scrolling, current ->
            Pages(reader, shown, viewHeight, focus, questionOpen || modeOpen, scrolling, current, turn, onBack)
            val retry: () -> Unit = {
                reader.retry()
                focus.requestFocus()
            }
            if (view == ReaderView.Opening) CircularProgressIndicator(Modifier.align(Alignment.Center))
            val failed = view as? ReaderView.Failed
            val overflows = overlayScroll.canScrollForward || overlayScroll.canScrollBackward
            Column(
                modifier = Modifier.align(if (failed == null) Alignment.BottomCenter else Alignment.Center)
                    .padding(16.dp).widthIn(max = 560.dp)
                    .verticalScroll(overlayScroll, enabled = overflows)
                    .then(if (!overflows && shown?.mode == ReadingMode.Continuous) Modifier.columnInput(reader, scrolling, shown.hides, current) else Modifier),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (failed != null) {
                    Message(failed.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Actions(failed.actions, retry, library)
                }
                shown?.problem?.let { Problem(it, retry, library) }
                if (shown?.offersReadMark == true) {
                    ReadMarkOffer(
                        onMarkRead = {
                            reader.markRead()
                            focus.requestFocus()
                        },
                        onDismiss = {
                            reader.declineReadMark()
                            focus.requestFocus()
                        },
                    )
                } else shown?.claimedPage?.let { page ->
                    ClaimedPlaceOffer(
                        page = page,
                        onGo = {
                            reader.goToClaimedPlace()
                            focus.requestFocus()
                        },
                        onDismiss = {
                            reader.declineClaimedPlace()
                            focus.requestFocus()
                        },
                    )
                }
                shown?.notice?.let { Bar { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
                shown?.waiting?.let { Bar { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }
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
    if (modeOpen && shown != null) {
        ReadingModeSheet(shown.mode, shown.direction, onChoose = reader::setLayout, close = { modeOpen = false })
    }
}

/** Recreate both scrollable inputs with their state so a fling cannot move or settle a restored view. */
@Composable
private fun ReaderViewport(
    reader: ChapterReader,
    hides: Int,
    hidden: Boolean,
    modifier: Modifier,
    content: @Composable BoxScope.(ScrollableState, () -> Boolean) -> Unit,
) {
    key(reader, hides, hidden) {
        // A handler created while hidden may still receive input before the restore reaches composition.
        fun current() = !hidden && (reader.view.value as? ReaderView.Showing)?.hides == hides
        val scrolling = rememberScrollableState { delta -> if (current()) reader.scrollBy(delta) else 0f }
        LaunchedEffect(scrolling, reader) {
            var wasScrolling = false
            snapshotFlow { scrolling.isScrollInProgress }.collect { inProgress ->
                if (wasScrolling && !inProgress && current()) reader.settle()
                wasScrolling = inProgress
            }
        }
        Box(modifier) { content(scrolling, ::current) }
    }
}

/** Pages of the chapter that cannot be shown, wherever they are, and what can be done about them. */
@Composable
private fun Problem(problem: ReaderProblem, retry: () -> Unit, library: ReaderLibraryActions?) {
    Bar {
        Column {
            Text(problem.message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            val downloading = library?.takeIf { it.readsSources && ReaderAction.DownloadAgain in problem.actions }
            val said = if (downloading?.downloadingAgain == true) "Asking for the damaged pages…" else downloading?.downloadAgainOutcome
            if (said != null) {
                Text(said, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            Actions(problem.actions, retry, library, inverse = true)
        }
    }
}

/** Buttons for [actions]: Retry calls [retry], and Rescan and Relink ask [library] when there is one. */
@Composable
private fun Actions(actions: Set<ReaderAction>, retry: () -> Unit, library: ReaderLibraryActions?, inverse: Boolean = false) {
    val color = if (inverse) MaterialTheme.colorScheme.inversePrimary else MaterialTheme.colorScheme.primary
    if (library?.readsSources == false && (ReaderAction.DownloadAgain in actions || ReaderAction.UseNewPages in actions)) {
        Text(SOURCES_UNAVAILABLE, style = MaterialTheme.typography.bodyMedium)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (ReaderAction.Retry in actions) TextButton(onClick = retry) { Text("Retry", color = color) }
        if (library?.readsSources == true && ReaderAction.UseNewPages in actions) TextButton(onClick = library.onUseNewPages) { Text("Use new pages", color = color) }
        if (library?.readsSources == true && ReaderAction.DownloadAgain in actions) {
            val offered = !library.downloadingAgain
            TextButton(onClick = library.onDownloadAgain, enabled = offered) { Text("Download again", color = if (offered) color else color.copy(alpha = 0.5f)) }
        }
        if (library != null && ReaderAction.Rescan in actions) {
            TextButton(onClick = library.onRescan, enabled = library.enabled) { Text("Rescan", color = if (library.enabled) color else color.copy(alpha = 0.5f)) }
        }
        if (library != null && ReaderAction.Relink in actions) {
            TextButton(onClick = library.onRelink, enabled = library.enabled) { Text("Relink", color = if (library.enabled) color else color.copy(alpha = 0.5f)) }
        }
    }
}

/** Says why a chapter read to its end still counts as unread, with a button that marks it read and one that uncovers the page. */
@Composable
private fun ReadMarkOffer(onMarkRead: () -> Unit, onDismiss: () -> Unit) {
    Bar {
        Column {
            Text(
                "Not every page was read in this visit, so this chapter stays unread.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onMarkRead) { Text("Mark as read", color = MaterialTheme.colorScheme.inversePrimary) }
                TextButton(onClick = onDismiss) { Text("Not now", color = MaterialTheme.colorScheme.inversePrimary) }
            }
        }
    }
}

/** Says where the other app stopped in the chapter, with a button that goes near that page and one that leaves it. */
@Composable
private fun ClaimedPlaceOffer(page: Int, onGo: () -> Unit, onDismiss: () -> Unit) {
    Bar {
        Column {
            Text(
                "The other app stopped on page $page.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onGo) { Text("Go to page $page", color = MaterialTheme.colorScheme.inversePrimary) }
                TextButton(onClick = onDismiss) { Text("Not now", color = MaterialTheme.colorScheme.inversePrimary) }
            }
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

private fun List<VisiblePage>.pageNumbers(viewHeight: Int): String? {
    fun VisiblePage.hasRows() = maxOf(0, snapEdge(top)) < minOf(viewHeight, snapEdge(bottom))
    val first = firstOrNull { it.hasRows() }?.number ?: return null
    val last = last { it.hasRows() }.number
    return if (first == last) "Page $first" else "Pages $first–$last"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderTitle(title: String, pageNumbers: String?) {
    val barHeight = TopAppBarDefaults.TopAppBarExpandedHeight
    val titleLine = 18.sp
    val pageLine = 14.sp
    val showTitle = pageNumbers == null || with(LocalDensity.current) {
        titleLine.roundToPx() + pageLine.roundToPx() <= barHeight.roundToPx()
    }
    Column(Modifier.heightIn(max = barHeight).semantics { if (!showTitle) contentDescription = title }) {
        if (showTitle) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                lineHeight = titleLine,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (pageNumbers != null) {
            Text(
                pageNumbers,
                style = MaterialTheme.typography.labelSmall,
                autoSize = if (showTitle) null else TextAutoSize.StepBased(
                    minFontSize = 6.sp,
                    maxFontSize = MaterialTheme.typography.labelSmall.fontSize,
                ),
                lineHeight = pageLine,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReadingModeSheet(
    mode: ReadingMode,
    direction: ReadingDirection,
    onChoose: (ReadingMode, ReadingDirection) -> Unit,
    close: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = close,
        modifier = Modifier.onPreviewKeyEvent { event ->
            if (event.key != Key.Escape || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            close()
            true
        },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        sheetGesturesEnabled = false,
        dragHandle = null,
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Reading mode", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            val closeButton = remember { FocusRequester() }
            TextButton(onClick = close, modifier = Modifier.focusRequester(closeButton)) { Text("Close") }
            LaunchedEffect(closeButton) { closeButton.requestFocus() }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Layout", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val pagedDirection = if (mode == ReadingMode.Continuous) ReadingDirection.RightToLeft else direction
                for ((choice, label) in ReadingModeChoices) {
                    LayoutChoice(label, selected = choice == mode, enabled = true) {
                        close()
                        onChoose(choice, if (choice == ReadingMode.Continuous) ReadingDirection.TopToBottom else pagedDirection)
                    }
                }
            }
            HorizontalDivider()
            Text("Reading direction", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((choice, label) in ReadingDirectionChoices) {
                    LayoutChoice(label, selected = choice == direction, enabled = mode != ReadingMode.Continuous) {
                        close()
                        onChoose(mode, choice)
                    }
                }
            }
        }
    }
}

internal val ReadingModeChoices = listOf(ReadingMode.Continuous to "Continuous", ReadingMode.SinglePage to "Single page", ReadingMode.TwoPages to "Two pages")

internal val ReadingDirectionChoices = listOf(
    ReadingDirection.RightToLeft to "Right to left",
    ReadingDirection.LeftToRight to "Left to right",
    ReadingDirection.TopToBottom to "Top to bottom",
)

@Composable
internal fun LayoutChoice(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        label = { Text(label) },
        onClick = onClick,
        enabled = enabled,
        leadingIcon = if (selected) ({ Icon(Check, contentDescription = null, modifier = Modifier.size(18.dp)) }) else null,
    )
}

/**
 * The area pages are drawn in. It reports its size to [reader], and passes the person's scrolling
 * to it in a column, or their page turns to [turn] a page at a time. It takes the keyboard through
 * [focus] when it appears and after the reading mode sheet or a library question closes.
 */
@Composable
private fun Pages(
    reader: ChapterReader,
    shown: ReaderView.Showing?,
    viewHeight: MutableIntState,
    focus: FocusRequester,
    modalOpen: Boolean,
    scrolling: ScrollableState,
    current: () -> Boolean,
    turn: (forward: Boolean) -> Unit,
    onBack: () -> Unit,
) {
    LaunchedEffect(focus, modalOpen) { if (!modalOpen) focus.requestFocus() }
    val paged = shown != null && shown.mode != ReadingMode.Continuous
    val direction = shown?.direction ?: ReadingDirection.TopToBottom
    // Wheel movement and gestures under way when the reader was hidden start over.
    val hides = shown?.hides ?: 0
    val swipeDistance = with(LocalDensity.current) { SWIPE_DISTANCE.toPx() }
    val latestTurn by rememberUpdatedState(turn)
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .onSizeChanged {
                viewHeight.intValue = it.height
                reader.setViewport(it.width, it.height)
            }
            .then(
                if (paged) {
                    Modifier.pageTurns(direction, swipeDistance, hides, current) { latestTurn(it) }
                } else {
                    Modifier.columnInput(reader, scrolling, hides, current)
                },
            )
            .focusRequester(focus)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (event.key == Key.Escape) {
                    onBack()
                    return@onKeyEvent true
                }
                if (paged) {
                    turn(direction.turnsForward(event.key) ?: return@onKeyEvent false)
                    return@onKeyEvent true
                }
                val height = viewHeight.intValue
                val step = when (event.key) {
                    Key.PageDown, Key.Spacebar -> height * 0.9f
                    Key.PageUp -> -height * 0.9f
                    Key.DirectionDown -> height * 0.1f
                    Key.DirectionUp -> -height * 0.1f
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
            drawPages(pages)
            shown?.let { reader.drawn(it.frame) }
        }
        val density = LocalDensity.current
        for (page in pages) {
            val top = maxOf(page.top, 0f)
            val bottom = minOf(page.bottom, viewHeight.intValue.toFloat())
            if (bottom <= top) continue
            // Placed from the view's physical top left, as the pages are drawn, whichever way the interface reads.
            val placed = Modifier
                .align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset(page.left.roundToInt(), top.roundToInt()) }
                .height(with(density) { (bottom - top).toDp() })
            PageLabel(page, page.width?.let { width -> placed.width(with(density) { width.toDp() }) } ?: placed.fillMaxWidth())
        }
    }
}

private fun Modifier.columnInput(reader: ChapterReader, scrolling: ScrollableState, hides: Int, current: () -> Boolean): Modifier =
    scrollable(scrolling, Orientation.Vertical, reverseDirection = true).mouseDrags(reader, hides, current)

/**
 * Moves the column of [reader] with the mouse while its primary button drags it, which scrolling
 * leaves to touch, and settles once the button is released, not when the reader closes first or
 * is hidden, as [hides] counts.
 */
private fun Modifier.mouseDrags(reader: ChapterReader, hides: Int, current: () -> Boolean): Modifier = pointerInput(reader, hides) {
    awaitEachGesture {
        val down = awaitFirstDown()
        if (down.type != PointerType.Mouse || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        var moved = false
        // Leaving the reader mid-drag ends it with a release already consumed, so closing never keeps that movement.
        val released = drag(down.id) { change ->
            val delta = change.positionChange().y
            change.consume()
            if (delta != 0f && current()) {
                // Dragging the pages up brings later pages into view.
                reader.scrollBy(-delta)
                moved = true
            }
        }
        if (moved && released && current()) reader.settle()
    }
}

/** Whether [key] turns forward, or back, through pages read in this direction, or null when it does not turn them. */
private fun ReadingDirection.turnsForward(key: Key): Boolean? = when (key) {
    Key.PageDown, Key.Spacebar, Key.DirectionDown -> true
    Key.PageUp, Key.DirectionUp -> false
    Key.DirectionLeft -> when (this) {
        ReadingDirection.RightToLeft -> true
        ReadingDirection.LeftToRight -> false
        ReadingDirection.TopToBottom -> null
    }
    Key.DirectionRight -> when (this) {
        ReadingDirection.RightToLeft -> false
        ReadingDirection.LeftToRight -> true
        ReadingDirection.TopToBottom -> null
    }
    else -> null
}

/**
 * Turns pages read in [direction] with [turn]: a tap on the third of the view that the next page
 * comes from turns forward and one on the opposite third turns back, a swipe of at least
 * [swipeDistance] pixels brings the next or previous page in, and the mouse wheel turns once a
 * whole notch has gathered, then rests for [WHEEL_REST_MILLIS] so one flick turns one page. A
 * swipe or part of a notch under way when the reader is hidden, as [hides] counts, is dropped.
 */
private fun Modifier.pageTurns(
    direction: ReadingDirection,
    swipeDistance: Float,
    hides: Int,
    current: () -> Boolean,
    turn: (forward: Boolean) -> Unit,
): Modifier = this
    .pointerInput(direction, hides) {
        detectTapGestures { position ->
            if (!current()) return@detectTapGestures
            val (along, length) = if (direction == ReadingDirection.TopToBottom) position.y to size.height else position.x to size.width
            val third = when {
                along < length / 3f -> -1
                along > length * 2f / 3f -> 1
                else -> return@detectTapGestures
            }
            // The next page comes from the left when reading right to left, and from the right or below otherwise.
            turn(if (direction == ReadingDirection.RightToLeft) third < 0 else third > 0)
        }
    }
    .pointerInput(direction, hides) {
        var dragged = Offset.Zero
        detectDragGestures(
            onDragStart = { dragged = Offset.Zero },
            onDrag = { change, amount ->
                change.consume()
                dragged += amount
            },
            onDragEnd = {
                val along = when (direction) {
                    ReadingDirection.RightToLeft -> dragged.x
                    ReadingDirection.LeftToRight -> -dragged.x
                    ReadingDirection.TopToBottom -> -dragged.y
                }
                if (abs(along) >= swipeDistance && current()) turn(along > 0)
            },
        )
    }
    .pointerInput(direction, hides) {
        awaitPointerEventScope {
            var gathered = 0f
            var restUntil = Long.MIN_VALUE
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Scroll || !current()) continue
                val change = event.changes.first()
                val delta = change.scrollDelta
                change.consume()
                if (change.uptimeMillis < restUntil) {
                    gathered = 0f
                    continue
                }
                gathered += when (direction) {
                    ReadingDirection.TopToBottom -> delta.y
                    ReadingDirection.LeftToRight -> delta.y + delta.x
                    ReadingDirection.RightToLeft -> delta.y - delta.x
                }
                if (abs(gathered) >= 1f) {
                    turn(gathered > 0)
                    gathered = 0f
                    restUntil = change.uptimeMillis + WHEEL_REST_MILLIS
                }
            }
        }
    }

/** How far a swipe must go to turn a page. */
private val SWIPE_DISTANCE = 48.dp

/** How long the mouse wheel rests after it turned a page. */
private const val WHEEL_REST_MILLIS = 300L

/** Draws the decoded bands of [pages] on the whole view rows and columns [drawnRows] and [drawnColumns] give. */
internal fun DrawScope.drawPages(pages: List<VisiblePage>) {
    for (page in pages) {
        val columns = page.drawnColumns(size.width.toInt())
        if (columns.isEmpty()) continue
        val left = columns.first
        val right = columns.last + 1
        for (tile in page.tiles) {
            val rows = page.drawnRows(tile)
            if (rows.isEmpty() || rows.last < 0 || rows.first >= size.height) continue
            drawImage(
                image = tile.image,
                dstOffset = IntOffset(left, rows.first),
                dstSize = IntSize(right - left, rows.last + 1 - rows.first),
                filterQuality = FilterQuality.Medium,
            )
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

/** A line icon drawn from [pathData] on a 24 × 24 grid. */
private fun lineIcon(name: String, pathData: String): ImageVector =
    ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
        .addPath(
            pathData = addPathNodes(pathData),
            stroke = SolidColor(androidx.compose.ui.graphics.Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        .build()

private val PreviousChapter: ImageVector by lazy { lineIcon("PreviousChapter", "M6 5V19M18 5L10 12L18 19") }

private val NextChapter: ImageVector by lazy { lineIcon("NextChapter", "M18 5V19M6 5L14 12L6 19") }

/** An open book. */
private val ReadingModeIcon: ImageVector by lazy { lineIcon("ReadingMode", "M12 6.5C10 5 7 4.5 3 5V18.5C7 18 10 18.5 12 20C14 18.5 17 18 21 18.5V5C17 4.5 14 5 12 6.5ZM12 6.5V20") }

private val Check: ImageVector by lazy { lineIcon("Check", "M5 12.5L10 17.5L19 7") }

internal val BackArrow: ImageVector by lazy {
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
