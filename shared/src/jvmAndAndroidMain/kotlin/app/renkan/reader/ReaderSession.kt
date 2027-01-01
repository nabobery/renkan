package app.renkan.reader

import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.CheckedImage
import app.renkan.library.index.PageReadException
import app.renkan.library.offline.DownloadUnavailableException
import app.renkan.library.offline.PageNotDownloadedException
import app.renkan.library.offline.StoredPageException
import app.renkan.library.offline.StoredPageUnreadableException
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ClaimedPlace
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageId
import app.renkan.library.storage.PageOrientation
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import app.renkan.library.storage.ReadingStateResetException
import app.renkan.source.SourceFailure
import app.renkan.source.SourceProblem
import app.renkan.source.SourceStatus
import app.renkan.source.explanation
import app.renkan.source.sourceProblem
import app.renkan.source.status
import java.io.IOException
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What opening a chapter found: its current [revision], the [start] to restore in it, its [pages],
 * and whether it was [completed] in this [generation]. Saves carry the generation and the revision,
 * so the library refuses them once either is out of date. [mode] and [direction] are the layout to
 * show it in, and [atEnd] opens it at its end instead of at [start]. [origin] says where its pages
 * are read from. [claimedPlace] is the page the other app stopped on, which the reader may offer to go to.
 */
internal class LoadedChapter(
    val chapterId: ChapterId,
    val generation: Long,
    val revision: ManifestRevision,
    val start: PageAnchor?,
    val pages: ChapterPages,
    val completed: Boolean = false,
    val mode: ReadingMode = ReadingMode.Continuous,
    val direction: ReadingDirection = ReadingDirection.TopToBottom,
    val atEnd: Boolean = false,
    val origin: ChapterOrigin = ChapterOrigin.Files,
    val claimedPlace: ClaimedPlace? = null,
) {
    /** Whether [page] can be read at all. A file's page without a digest has nothing to be checked against. */
    fun canRead(page: PageReference): Boolean = page.failure == null && (origin.readsSource || page.contentSha256 != null)
}

/** Where a chapter's pages are read from, which decides what completing it may read. */
internal sealed interface ChapterOrigin {
    /** Whether pages may come from a source, which takes the digest of the first image read of them. */
    val readsSource: Boolean

    /** A file or folder on this device. The checks at the end read every page without evidence. */
    data object Files : ChapterOrigin {
        override val readsSource get() = false
    }

    /** A source, asked for each page as it is read. Nothing is asked of it only to complete the chapter. */
    data object Source : ChapterOrigin {
        override val readsSource get() = true
    }

    /** A downloaded copy of the chapter's revision, whose [kept] pages are read from files and the others from its source. */
    class Download(val kept: KeptPages) : ChapterOrigin {
        override val readsSource get() = true
    }
}

/** The pages of a downloaded copy that are in its files, as last looked up. */
internal interface KeptPages {
    fun isKept(page: PageId): Boolean

    /** Whether every page of the copy's revision is in its files. */
    val complete: Boolean

    /** Looks the copy up again, so pages kept since it opened are read from their files. */
    suspend fun lookAgain()
}

/** The library cannot reach a chapter's file or folder. */
internal class ChapterUnavailableException(message: String) : IOException(message)

/**
 * One chapter shown as a single column or a screen of pages at a time, as [ChapterReader]
 * describes. A [carriedLayout] from the chapter read before it is the layout until the chapter
 * opens, and the one it then opens in.
 *
 * In a column, the point at the top of the view, as a page and a part of its height, is the place.
 * A page-at-a-time layout shows the screen holding the place's page. Laying the pages out again for
 * another view size or layout, or once a page's size is known, keeps that place, so nothing moves
 * under the person. Only [scrollBy] and [turn] change it, and [settle], a turn or [setLayout] then
 * saves it once. A chapter opened at its end stays there until the person moves or chooses another
 * layout, even when pages turn out to have another size. Choosing another layout keeps the page
 * the end showed as the place. A page's size and orientation, once read, lay it out the same way
 * whether it was read to be shown or to check the chapter.
 *
 * Pages near the view are read once into private bytes and decoded on background threads in
 * full-width bands, never as a whole image, at the largest power-of-two reduction that keeps them
 * at least as wide as the view. A page at a time, the pages on show are read and decoded first:
 * pages of the screens on either side wait until the screen on show is drawn or its pages failed,
 * so they never hold a decoder or a turn to read the chapter that it needs. When the screen on show
 * changes while its pages still need reading, reads of pages no longer on show that have not
 * finished stop, and those pages wait for their turn again. Every page open for decoding, every
 * byte kept and every band holds
 * a reservation of the process-wide [ReaderResources], and each is released once: when the page
 * leaves the area around the view, when a band is no longer needed, or when the session closes.
 *
 * A visible band waits in the queue for room only when the bands the view needs and the band's
 * decoding fit the pixel budget together, beside the bands the views of other sessions sharing
 * [ReaderResources] claim, so it waits only for work in progress. While it waits, every other
 * session drops the bands it holds outside its view, again whenever what any session claims
 * changes, and keeps none it decodes ahead. A page that cannot fit beside its own view says it is
 * too large instead. A band that cannot fit beside what other views claim puts the view in the
 * line of [ReaderResources]: it gives back every band and says it waits for image memory other
 * reader windows use, and its pages decode nothing and hold no decoder slot or place in the queue
 * until it takes the turn, which it keeps until its view is drawn. Whenever what any session
 * claims changes, as when its view, the line or the turn changes or a session hides or closes,
 * every wait is judged again from the view as it is then, the line's included: a band no longer
 * wanted stops waiting, one that no longer fits beside the view fails its page, and one that no
 * longer fits beside the others puts the view in line, or at its end once it held the turn.
 *
 * Every page read and band decoded is evidence for [ChapterCompletion], counted only for the
 * attempt it started in. The chapter's end is drawn by a frame that shows every band the view needs
 * from every visible page, without a failure, down to the last band of the last page. Once a frame
 * the person brought to the end draws it, pages without evidence are read and decoded one at a
 * time, and only while the person stays at the end: each holds one decoder slot and waits in the
 * queue for pixel room only beside the bands the view needs and what other views claim. A page that
 * cannot fit beside the view fails with a Retry, and the others are still checked. One that cannot
 * fit beside what other views claim gives back its decoder slot and waits, holding no pixels,
 * keeping the view drawn and saying it waits for image memory, until it fits as the views are then.
 * Joining the line stops the checks, and the next frame that draws the end starts them again. A page newly on show that still needs reading, as after choosing
 * another layout at the end, stops the checks so they never keep the chapter's reads from it, and
 * the next frame that draws the end checks the pages still without evidence. Checks never overlap,
 * even while a cancelled one finishes a decode. In a column, a frame drawn while the person still
 * scrolls completes nothing: [settle] completes the chapter from the latest such frame, so a release
 * needs no frame after it, unless the view left the end, was laid out again or lost its bands since.
 * Closing first saves neither that place nor the completion. Hiding the view, as while its window
 * is minimized, gives back every band and stops its pages' work and the checks until it shows
 * again. It ends the gesture under way as closing does, the person's arrival at the end with it, so
 * only input after the view shows again saves a place or completes the chapter, and work that ends
 * after the view hid is no evidence.
 * Nothing is asked of a chapter's source only to complete it, so there the checks read just the
 * pages that failed before a [retry]. Of a download they also read the pages in its files, once the
 * files were looked up again, and a complete download completes as a file does. While the person
 * stays at the end of a chapter from a source or a partial download, with every visible page drawn or
 * failed, the view offers to mark the chapter read once a page failed or lacks evidence that no work
 * in progress or file can bring. [markRead] then records it as the library's own mark does, apart
 * from the place, and closing waits for it.
 * A chapter loaded as completed is not checked again. The completion is saved with the place, and
 * every later save keeps it. A failed page stays failed until [retry], which looks the chapter up
 * again, and reads failed pages and the rows that failed again. Pages that a source already sent are
 * kept through it. Once saving stops because the library holds other pages or progress started over,
 * only opening the chapter again helps, so no action is offered.
 */
class ReaderSession internal constructor(
    override val title: String,
    override val chapterId: ChapterId,
    private val resources: ReaderResources,
    private val imaging: PageImaging,
    scope: CoroutineScope,
    private val load: suspend () -> LoadedChapter,
    private val save: suspend (ReadingPositionUpdate) -> Unit,
    private val mark: suspend (ChapterId, ManifestRevisionId, Long) -> Unit,
    private val recheckClaimedPlace: suspend () -> ClaimedPlace? = { null },
    carriedLayout: Pair<ReadingMode, ReadingDirection>? = null,
) : ChapterReader {

    private val state = MutableStateFlow<ReaderView>(ReaderView.Opening)
    override val view: StateFlow<ReaderView> = state.asStateFlow()

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + job)

    /** Reading, checking and decoding pages, which a retry stops and waits for before replacing the pages. */
    private val pageJob = SupervisorJob(job)
    private val pageWork = CoroutineScope(scope.coroutineContext + pageJob)

    // Everything below is guarded by lock.
    private val lock = Any()
    private var chapter: LoadedChapter? = null
    private var aspects: Array<Double?> = emptyArray()
    private var viewWidth = 0
    private var viewHeight = 0
    private var mode = carriedLayout?.first ?: ReadingMode.Continuous
    private var direction = if (mode == ReadingMode.Continuous) ReadingDirection.TopToBottom else carriedLayout!!.second

    /** [mode] and [direction] are the person's: carried from another chapter, chosen, or loaded with the chapter. */
    private var layoutKnown = carriedLayout != null
    private var layout: ContinuousLayout? = null
    private var paged: PagedLayout? = null

    /** The screen of [paged] on show. */
    private var screen = 0

    /** The chapter opened at its end, and the person has not moved since. */
    private var heldAtEnd = false
    private var scroll = 0.0
    private var anchor = LayoutAnchor(0, 0.0)
    private var moved = false
    private var furthest: LayoutAnchor? = null
    private var notice: String? = null
    private var saving = true
    private var closed = false
    private val pages = HashMap<Int, PageWork>()
    private var completion: ChapterCompletion? = null

    /** Why pages failed in their current attempt, for pages the library recorded as readable. */
    private val failures = HashMap<Int, PageProblem>()

    /** Why a retry could not look the chapter up, until one succeeds. */
    private var unreachable: PageProblem? = null

    /** The person's own input brought the view to the end of the chapter, and it stayed there. */
    private var arrived = false

    /** The person scrolled the column since the last [settle], so neither the place nor a completion it earns is saved yet. */
    private var unsettled = false

    /** What the latest frame drawn while [unsettled] showed, from which [settle] completes the chapter without another frame. */
    private var heldFrame: FrameFacts? = null

    /** The person wants no read mark offered before they reach the end again. */
    private var declinedReadMark = false

    /** The place the other app stopped on, while the person may still go there. */
    private var claimedOffer: ClaimedPlace? = null

    /** The person took the offered place, and the library is checking that it still holds. */
    private var acceptingClaim = false

    /** The view jumped to the offered place, and the person has not moved since. */
    private var jumpedToClaim = false

    /** The pages without evidence of a chapter with a file were checked since the person arrived at the end. */
    private var checked = false
    private var checks: Job? = null

    /** Pages of a chapter from a source that failed before a retry, which the person thereby asked for again, until the checks read them. */
    private val retried = HashSet<Int>()

    /** Records that the person marked the chapter read, until that succeeded or failed. */
    private var marking: Job? = null

    /** Held by checks until their last decode and cleanup finish, even once they were cancelled. */
    private val checking = Mutex()
    private var reloading: Job? = null

    /** Numbers each look-up of the chapter. Only the latest may show what it found. */
    private var lookups = 1

    /** The latest look-up has not shown what it found yet, so [retry] waits for it instead of starting another. */
    private var lookingUp = true

    /** Saving stopped because the library holds other pages or progress started over. */
    private var stale = false

    /** The latest generation the library reported for this chapter, which a session opened in an earlier one is behind. */
    private var libraryGeneration = -1L

    /** Whether the frame numbered [frame] draws the end of the chapter, as [ReaderSession] describes. */
    private var endShown = false

    /** A retry is replacing the chapter's pages, so no page work starts until it is done. */
    private var replacingPages = false

    /** A save that recorded the chapter as completed succeeded. */
    private var savedCompleted = false

    /** The latest settled place to save. Only its outcome decides whether the place is saved. */
    private var latestSave: ReadingPositionUpdate? = null

    /** The [latestSave] when saving it failed, sent again on the next [settle], or once more on [close]. */
    private var failedSave: ReadingPositionUpdate? = null

    /** Identifies what [state] shows, as [ReaderView.Showing.frame]. */
    private var frame = 0L

    /** Visible bands of this session waiting for room. While any wait in any session, bands decoded ahead of the view are not kept. */
    private var visibleWaiting = 0

    /** Nothing of the view can be seen, as while its window is minimized, so no page is read or decoded and no band kept. */
    private var hidden = false

    /** Counts the times the view was hidden. What work started before the latest time finds is no evidence. */
    private var hides = 0

    /** The person gave input since the view last showed again, so [settle] may save or complete. */
    private var inputSinceShown = true

    /** The bands every page needs for what is visible now, set by [refresh]. */
    private var visibleBands: Set<VisibleBand> = emptySet()

    /** The view's place in the line of [ReaderResources], while it waits there for pixels other views need or holds the turn. */
    private var place: ReaderResources.Place? = null

    /** A band admitted before the latest join is stale even once the view has taken its turn. */
    private var lineJoins = 0

    /** Checks at the end waiting, holding nothing, for pixels other views need. */
    private var checksWaiting = 0

    /** Pages around the view may be read and decoded now: always in a column, and a page at a time once the screen on show is drawn. Set by [refresh]. */
    private val aroundMayStart = MutableStateFlow(true)
    private val closeFinished = CompletableDeferred<Unit>()

    private val saves = Channel<ReadingPositionUpdate>(Channel.CONFLATED)
    private var loading: Job = work.launch { open(1) }
    private val saver = work.launch {
        for (update in saves) saveSettled(update)
        // Closing stopped taking places. One that failed, even while closing, is sent once more.
        synchronized(lock) { failedSave?.takeIf { saving } }?.let { saveSettled(it) }
    }

    /** Saves a settled place and shows the outcome, which decides only while [update] is the [latestSave]. */
    private suspend fun saveSettled(update: ReadingPositionUpdate) {
        try {
            save(update)
            val cleared = synchronized(lock) {
                if (update.completed) savedCompleted = true
                val latest = update === latestSave
                if (latest) failedSave = null
                ((latest && notice == NOT_SAVED) || (update.completed && notice == NOT_MARKED)).also { if (it) notice = null }
            }
            if (cleared) refresh()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: ReadingStateResetException) {
            stopSaving(RESET)
        } catch (_: LibraryStaleStateException) {
            stopSaving(CHANGED)
        } catch (_: Exception) {
            synchronized(lock) {
                if (!saving) return@synchronized
                notice = NOT_SAVED
                if (update === latestSave) failedSave = update
            }
            refresh()
        }
    }

    override fun setViewport(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(lock) {
            if (width == viewWidth && height == viewHeight) return
            viewWidth = width
            viewHeight = height
            relayout()
        }
        refresh()
    }

    override fun scrollBy(delta: Float): Float {
        val moved = synchronized(lock) {
            if (hidden || mode != ReadingMode.Continuous) return 0f
            val layout = layout() ?: return 0f
            inputSinceShown = true
            val to = (scroll + delta).coerceIn(0.0, layout.maxScroll)
            val by = to - scroll
            val endThreshold = layout.maxScroll - EDGE
            val atEnd = to >= endThreshold
            val arriving = delta > 0 && atEnd && !arrived
            // A jump within EDGE of maxScroll already shows the end. The first forward scroll
            // only ends the jump, and the next one counts as reaching the end.
            if (arriving && jumpedToClaim && scroll >= endThreshold) {
                withdrawClaimedPlace()
                return 0f
            }
            if (arriving) {
                arrived = true
                withdrawClaimedPlace()
            }
            if (!atEnd) leaveTheEnd()
            if (by == 0.0) {
                if (!arriving) return 0f
            } else {
                scroll = to
                anchor = layout.anchorAt(to)
                this.moved = true
                heldAtEnd = false
                withdrawClaimedPlace()
            }
            unsettled = true
            by
        }
        refresh()
        return moved.toFloat()
    }

    override fun settle() {
        val update = synchronized(lock) {
            val chapter = chapter
            // A release that comes after the view hid and showed again ends a gesture that hiding already ended.
            if (!saving || closed || hidden || !inputSinceShown || chapter == null) return
            val held = heldFrame
            unsettled = false
            heldFrame = null
            val completes = held != null && completion?.onFrame(held.copy(atFinalEdge = atEnd() == true, arrivedByUser = arrived)) == true
            if (moved || completes) placeToSave(chapter) else failedSave ?: return
        }
        saves.trySend(update)
    }

    override fun setLayout(mode: ReadingMode, direction: ReadingDirection) {
        val shownDirection = if (mode == ReadingMode.Continuous) ReadingDirection.TopToBottom else direction
        val update = synchronized(lock) {
            if (closed || (mode == this.mode && shownDirection == this.direction)) return
            // The end on show becomes the place, so the new layout shows the page the person saw there.
            if (heldAtEnd && (if (this.mode == ReadingMode.Continuous) layout() else pagedLayout()) != null) heldAtEnd = false
            this.mode = mode
            this.direction = shownDirection
            layoutKnown = true
            unsettled = false
            relayout()
            val chapter = chapter?.takeIf { saving && !heldAtEnd && !jumpedToClaim }
            if (chapter == null) {
                null
            } else {
                moved = true
                // The place saved here supersedes the other app's, whether or not the person takes it later.
                withdrawClaimedPlace()
                placeToSave(chapter)
            }
        }
        refresh()
        update?.let { saves.trySend(it) }
    }

    override fun turn(forward: Boolean): PageTurn {
        val (turn, update) = synchronized(lock) {
            if (closed || hidden || mode == ReadingMode.Continuous) return PageTurn.None
            val chapter = chapter ?: return PageTurn.None
            val paged = pagedLayout() ?: return PageTurn.None
            inputSinceShown = true
            val next = if (forward) screen + 1 else screen - 1
            when {
                next in 0..paged.lastScreen -> {
                    screen = next
                    anchor = LayoutAnchor(paged.screens[next].first, 0.0)
                    heldAtEnd = false
                    if (next == paged.lastScreen && forward) arrived = true else leaveTheEnd()
                    moved = true
                    withdrawClaimedPlace()
                    PageTurn.Moved to (if (saving) placeToSave(chapter) else null)
                }
                !forward -> PageTurn.PastStart to null
                arrived -> PageTurn.PastEnd to null
                jumpedToClaim -> {
                    // A jump to the last screen is no arrival of the person's: this turn only ends it.
                    withdrawClaimedPlace()
                    PageTurn.None to null
                }
                else -> {
                    arrived = true
                    PageTurn.Arrived to null
                }
            }
        }
        if (turn == PageTurn.Moved || turn == PageTurn.Arrived) refresh()
        update?.let { saves.trySend(it) }
        return turn
    }

    override fun drawn(frame: Long) {
        val update = synchronized(lock) {
            if (closed || hidden || !saving || frame != this.frame) return
            // A jump never completes the chapter, whatever its pages show.
            if (jumpedToClaim) return
            val chapter = chapter ?: return
            val completion = completion ?: return
            // A chapter read before keeps its completion, so its pages need no checks.
            if (completion.completed) return
            val facts = FrameFacts(terminalDrawn = endShown, atFinalEdge = atEnd() ?: return, arrivedByUser = arrived)
            if (unsettled) {
                // The completion this frame earns waits, with the place, for the scrolling to settle.
                heldFrame = facts
                if (facts.terminalDrawn && facts.atFinalEdge && facts.arrivedByUser) checkPagesWithoutEvidence(chapter, completion)
                return
            }
            if (!completion.onFrame(facts)) {
                if (facts.terminalDrawn && facts.atFinalEdge && facts.arrivedByUser) checkPagesWithoutEvidence(chapter, completion)
                return
            }
            placeToSave(chapter)
        }
        saves.trySend(update)
    }

    override fun retry() {
        synchronized(lock) {
            if (closed || lookingUp) return
            val chapter = chapter
            val offered = if (chapter == null) (state.value as? ReaderView.Failed)?.actions else problem(chapter)?.actions
            if (ReaderAction.Retry !in offered.orEmpty()) return
            if (chapter == null) {
                state.value = ReaderView.Opening
                loading = lookUp { open(it) }
            } else {
                reloading = lookUp { reload(it) }
            }
        }
    }

    override fun markRead() {
        synchronized(lock) {
            if (closed || (state.value as? ReaderView.Showing)?.offersReadMark != true) return
            val chapter = chapter!!
            marking = work.launch { recordMark(chapter) }
            refresh()
        }
    }

    override fun declineReadMark() {
        synchronized(lock) {
            if (closed || (state.value as? ReaderView.Showing)?.offersReadMark != true) return
            declinedReadMark = true
        }
        refresh()
    }

    override fun goToClaimedPlace() {
        val place = synchronized(lock) {
            val offer = claimedOffer
            if (closed || offer == null || (state.value as? ReaderView.Showing)?.claimedPage == null) return
            acceptingClaim = true
            offer
        }
        refresh()
        work.launch { acceptClaimedPlace(place) }
    }

    override fun declineClaimedPlace() {
        synchronized(lock) {
            if (closed) return
            claimedOffer = null
        }
        refresh()
    }

    /**
     * Hiding gives back every band and stops every page's work and the checks, and ends the gesture
     * under way: movement not yet settled, the person's arrival at the end and any frame that drew it
     * are dropped, and input, releases and frames are ignored until the view shows again. After that,
     * only new input saves a place or completes the chapter. Work that ends after the view hid adds
     * no evidence. Showing again reads and decodes the pages around the place from the start.
     */
    override fun setHidden(hidden: Boolean) {
        synchronized(lock) {
            if (closed || this.hidden == hidden) return
            this.hidden = hidden
            if (hidden) {
                hides++
                leaveTheEnd()
                moved = false
                unsettled = false
                inputSinceShown = false
                place = null
                resources.withdraw(this)
                takePagesOffTheView()
            }
        }
        refresh()
    }

    /**
     * Checks again that the offered [place] still holds and goes there, or says why it can't. The
     * jump moves only the view: it saves no place and never counts as reaching the chapter's end.
     * Nothing jumps when the person moved meanwhile, when saving stopped, or when the person took
     * the offer back.
     */
    private suspend fun acceptClaimedPlace(place: ClaimedPlace) {
        var unchecked = false
        val again = try {
            recheckClaimedPlace()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            unchecked = true
            null
        }
        synchronized(lock) {
            acceptingClaim = false
            val chapter = chapter ?: return@synchronized
            if (closed || !saving || moved || claimedOffer == null) return@synchronized
            claimedOffer = null
            val holds = again == place && place.revisionId == chapter.revision.id &&
                place.generation == chapter.generation && place.page in chapter.revision.pages.indices
            if (!holds) {
                if (saving) notice = if (unchecked) CLAIMED_UNCHECKED else CLAIMED_CHANGED
                return@synchronized
            }
            anchor = LayoutAnchor(place.page, 0.0)
            heldAtEnd = false
            leaveTheEnd()
            relayout()
            jumpedToClaim = true
        }
        refresh()
    }

    /** Records the mark and shows the outcome. The chapter then counts as completed, so later places keep the mark. */
    private suspend fun recordMark(chapter: LoadedChapter) {
        try {
            mark(chapter.chapterId, chapter.revision.id, chapter.generation)
            synchronized(lock) {
                marking = null
                completion!!.onMarkedRead()
                savedCompleted = true
                if (notice == NOT_MARKED) notice = null
            }
            refresh()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: ReadingStateResetException) {
            stopSaving(RESET)
        } catch (_: LibraryStaleStateException) {
            stopSaving(CHANGED)
        } catch (_: Exception) {
            synchronized(lock) {
                marking = null
                if (saving) notice = NOT_MARKED
            }
            refresh()
        }
    }

    /**
     * Looks the chapter up again because the library now binds it to another file or folder. Unlike
     * [retry], a look-up already running is cancelled without waiting for it, and whatever it still
     * returns is released unseen, since it may hold the earlier file.
     */
    internal fun reopen() {
        synchronized(lock) {
            if (closed) return
            if (chapter == null) {
                loading.cancel()
                state.value = ReaderView.Opening
                loading = lookUp { open(it) }
            } else {
                reloading?.cancel()
                reloading = lookUp { reload(it) }
            }
        }
    }

    /** Starts the next look-up, which supersedes every earlier one. Called under lock. */
    private fun lookUp(block: suspend (Int) -> Unit): Job {
        val number = ++lookups
        lookingUp = true
        return work.launch { block(number) }
    }

    /** The place to save now, with the furthest place reached and the completion, which supersedes any earlier one. Called under lock. */
    private fun placeToSave(chapter: LoadedChapter): ReadingPositionUpdate {
        moved = false
        val reached = furthest?.takeIf { it.isAfter(anchor) } ?: anchor
        furthest = reached
        val position = ReadingPosition(PageAnchor(chapter.revision.pages[anchor.page].id, anchor.offset), mode, direction)
        return ReadingPositionUpdate(
            chapter.chapterId,
            chapter.generation,
            chapter.revision.id,
            position,
            PageAnchor(chapter.revision.pages[reached.page].id, reached.offset),
            completed = completion?.completed == true,
        ).also {
            latestSave = it
            failedSave = null
        }
    }

    /** The view is no longer at the end, so the person must reach it again, and checks for it stop. Called under lock. */
    private fun leaveTheEnd() {
        arrived = false
        heldFrame = null
        declinedReadMark = false
        checked = false
        checks?.cancel()
        checks = null
    }

    /**
     * The layout the chapter is shown in, which the next chapter opened from it keeps, or null while
     * neither the person, the library nor the session's maker said which.
     */
    internal val readingLayout: Pair<ReadingMode, ReadingDirection>? get() = synchronized(lock) { if (layoutKnown) mode to direction else null }

    /** Whether this session recorded the chapter as read to its end. */
    internal val savedAsRead: Boolean get() = synchronized(lock) { savedCompleted }

    /** The pages, counted from 0, with every check and decode their completion needs, in their current attempts. */
    internal val confirmedPages: List<Int>
        get() = synchronized(lock) { completion?.let { completion -> chapter?.revision?.pages?.indices?.filter { completion.isConfirmed(it) } }.orEmpty() }

    /** Whether the latest settled place failed to save and waits to be sent again. */
    internal val placeNotSaved: Boolean get() = synchronized(lock) { failedSave != null }

    /** Whether a look-up took the pages off the view to replace them and has not yet put the new ones in their place. */
    internal val replacingPagesOnShow: Boolean get() = synchronized(lock) { replacingPages }

    /** Whether closing stopped taking places to save, so only those already sent remain. */
    internal val stoppedTakingSaves: Boolean get() = saves.isClosedForSend

    /** The chapter and the revision of it on show, once it is open. */
    internal val shownRevision: Pair<ChapterId, ManifestRevisionId>?
        get() = synchronized(lock) { chapter?.let { it.chapterId to it.revision.id } }

    /** The library now holds other pages for this chapter, so places in these pages are no longer saved. */
    fun markChanged() = stopSaving(CHANGED)

    /**
     * The library's reading progress for this chapter is now in [generation]. When the session
     * opened an earlier one, or opens one later, it stops saving with its own notice, apart from
     * [markChanged]. Returns whether it stopped.
     */
    internal fun markReset(generation: Long): Boolean {
        val reset = synchronized(lock) {
            if (generation > libraryGeneration) libraryGeneration = generation
            val opened = chapter ?: return false
            opened.generation < libraryGeneration
        }
        if (reset) stopSaving(RESET)
        return reset
    }

    /**
     * Stops reading pages, takes the bands off the view, waits for decoding in progress, including
     * that of pages that already left the view, saves the last settled place, sending it once more
     * when saving it failed, even while closing, and releases everything the session holds. Waits
     * for a save or a read mark in progress, never for later input. Every call returns only once
     * closing finished.
     */
    suspend fun close() {
        val first = synchronized(lock) {
            if (closed) {
                false
            } else {
                closed = true
                place = null
                resources.withdraw(this)
                takePagesOffTheView()
                true
            }
        }
        if (!first) return closeFinished.await()
        try {
            withContext(NonCancellable) {
                synchronized(lock) { loading }.cancelAndJoin()
                // Pages that left the view are no longer listed, but their work may still be running,
                // and so may look-ups that a later one superseded.
                val lastMark = synchronized(lock) { marking }
                val running = job.children.filter { it !== saver && it !== lastMark }.toList()
                running.forEach { it.cancel() }
                try {
                    synchronized(lock) { chapter }?.pages?.close()
                } catch (_: IOException) {
                    // Nothing is read from the pages any more, and closing released what it could.
                } finally {
                    running.joinAll()
                    lastMark?.join()
                    saves.close()
                    saver.join()
                    job.cancel()
                }
            }
        } finally {
            closeFinished.complete(Unit)
        }
    }

    /** Opens the chapter as look-up [number]. */
    private suspend fun open(number: Int) {
        val loaded = try {
            load()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val problem = describeOpening(failure)
            synchronized(lock) {
                if (!closed && number == lookups) {
                    lookingUp = false
                    state.value = ReaderView.Failed(problem.message, problem.actions)
                }
            }
            return
        }
        synchronized(lock) {
            if (closed || number != lookups) {
                loaded.pages.close()
                return
            }
            lookingUp = false
            if (loaded.revision.pages.isEmpty()) {
                loaded.pages.close()
                state.value = ReaderView.Failed("This chapter has no pages.", setOf(ReaderAction.Rescan))
                return
            }
            chapter = loaded
            claimedOffer = loaded.claimedPlace?.takeIf { place ->
                loaded.start == null && !loaded.atEnd && place.revisionId == loaded.revision.id &&
                    place.generation == loaded.generation && place.page in loaded.revision.pages.indices
            }
            if (loaded.generation < libraryGeneration) {
                saving = false
                notice = RESET
                stale = true
                withdrawClaimedPlace()
            }
            completion = ChapterCompletion(loaded.revision.pages.size, loaded.completed).also { completion ->
                loaded.revision.pages.forEachIndexed { index, page -> if (!loaded.canRead(page)) completion.onFailed(index, completion.attempt(index)) }
            }
            aspects = loaded.revision.pages.map { page -> page.shownAspect() }.toTypedArray()
            mode = loaded.mode
            direction = if (loaded.mode == ReadingMode.Continuous) ReadingDirection.TopToBottom else loaded.direction
            layoutKnown = true
            heldAtEnd = loaded.atEnd
            anchor = loaded.start
                ?.let { start -> loaded.revision.pages.indexOfFirst { it.id == start.pageId }.takeIf { it >= 0 }?.let { LayoutAnchor(it, start.offset) } }
                ?: LayoutAnchor(0, 0.0)
        }
        refresh()
    }

    /**
     * Looks the chapter up again as look-up [number] and, when it holds the same revision in the
     * same generation, reads it from what the library found: failed pages start a new attempt, and
     * every page is read again, except that a source is not asked for the pages it already sent.
     * Otherwise saving stops, since the person must open the chapter again. A look-up that is no
     * longer the latest changes nothing, and the latest one that does not replace the pages lets the
     * current ones be read again.
     */
    private suspend fun reload(number: Int) {
        var loaded: LoadedChapter? = null
        var installed = false
        try {
            loaded = try {
                load()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                synchronized(lock) {
                    if (number == lookups) {
                        lookingUp = false
                        if (!stale) unreachable = describeOpening(failure)
                    }
                }
                return
            }
            // The work on the pages being replaced, including that of pages that already left the view.
            // Work a later look-up starts is not among it.
            var replacedWork = emptyList<Job>()
            val stopped = synchronized(lock) {
                val chapter = chapter!!
                when {
                    closed || number != lookups -> return
                    loaded.generation != chapter.generation -> RESET.also { lookingUp = false }
                    loaded.revision.id != chapter.revision.id -> CHANGED.also { lookingUp = false }
                    else -> {
                        replacingPages = true
                        val kept = if (loaded.origin.readsSource) pages.filterValues { it.read && it.failure == null } else emptyMap()
                        takePagesOffTheView(except = kept.keys)
                        val keptWork = kept.values.mapTo(HashSet()) { it.job }
                        replacedWork = pageJob.children.filter { it !in keptWork }.toList()
                        null
                    }
                }
            }
            if (stopped != null) {
                stopSaving(stopped)
                return
            }
            replacedWork.forEach { it.cancel() }
            replacedWork.joinAll()
            val replaced = synchronized(lock) {
                if (closed || number != lookups) return
                val replaced = chapter!!.pages
                chapter = loaded
                failures.keys.forEach { completion!!.onRetry(it) }
                if (loaded.origin.readsSource) retried += failures.keys
                // A page kept above may have failed since.
                failures.keys.forEach { pages.remove(it)?.job?.cancel() }
                failures.clear()
                unreachable = null
                checked = false
                replacingPages = false
                lookingUp = false
                installed = true
                replaced
            }
            try {
                replaced.close()
            } catch (_: IOException) {
                // Nothing reads the earlier pages any more, and closing released what it could.
            }
        } finally {
            if (!installed) {
                withContext(NonCancellable) {
                    synchronized(lock) {
                        if (number == lookups) {
                            replacingPages = false
                            lookingUp = false
                        }
                    }
                    try {
                        loaded?.pages?.close()
                    } catch (_: IOException) {
                        // Nothing read these pages.
                    }
                }
            }
            refresh()
        }
    }

    /** Stops the work of every page [except] those and shows none of its bands, which that work then releases. Called under lock. */
    private fun takePagesOffTheView(except: Set<Int> = emptySet()) {
        pages.keys.filter { it !in except }.forEach { pages.remove(it)!!.job.cancel() }
        checks?.cancel()
        checks = null
        endShown = false
        heldFrame = null
        (state.value as? ReaderView.Showing)?.let { shown -> state.value = shown.copy(pages = shown.pages.map { if (it.number - 1 in except) it else it.copy(tiles = emptyList()) }, frame = ++frame) }
    }

    /** Stops saving with [message], [CHANGED] or [RESET], after which only opening the chapter again helps. */
    private fun stopSaving(message: String) {
        synchronized(lock) {
            saving = false
            notice = message
            stale = true
            failedSave = null
            unreachable = null
            // A place that can no longer be saved is no longer one the reader may go to.
            withdrawClaimedPlace()
        }
        refresh()
    }

    private fun LayoutAnchor.isAfter(other: LayoutAnchor) = page > other.page || (page == other.page && offset > other.offset)

    /** Bytes of the bands every page needs for what is visible now. Called under lock. */
    private fun visibleBandBytes(): Long = pages.values.sumOf { it.visibleBytes() }

    private data class VisibleBand(val page: Int, val key: BandKey)

    /**
     * One state of what is needed. [StateFlow] compares these by identity, and [publish] makes a
     * new one only when the [needs] change, so a collector that looks late still sees a change even
     * when the needs went back to those it saw last.
     */
    private class Demand<T>(val needs: T)

    /** Makes [needs] the current demand unless they are the same as now. Called under lock. */
    private fun <T> MutableStateFlow<Demand<T>>.publish(needs: T) {
        if (value.needs != needs) value = Demand(needs)
    }

    /**
     * Lays the pages out again for the current view, page sizes and layout once next needed. What
     * was on show no longer counts as the chapter's end until [refresh] shows the new layout. Called
     * under lock.
     */
    private fun relayout() {
        layout = null
        paged = null
        endShown = false
        heldFrame = null
    }

    /**
     * Takes the size and orientation [image] has once page [index] was read and checked in
     * [attempt], and lays the pages out again when its shape changed. Returns null when that
     * attempt is no longer current or the session closed, and otherwise whether the shape changed.
     * Called under lock.
     */
    private fun takeVerifiedShape(index: Int, attempt: Int, image: CheckedImage): Boolean? {
        if (closed || !completion!!.onVerified(index, attempt)) return null
        val aspect = image.shownHeight.toDouble() / image.shownWidth
        if (aspects[index] == aspect) return false
        aspects[index] = aspect
        relayout()
        return true
    }

    /** The column for the current view and page sizes, with the place restored in it. Called under lock. */
    private fun layout(): ContinuousLayout? {
        layout?.let { return it }
        if (chapter == null || viewWidth == 0) return null
        return ContinuousLayout(viewWidth, viewHeight, aspects.toList()).also {
            layout = it
            scroll = if (heldAtEnd) it.maxScroll else it.scrollFor(anchor)
            if (heldAtEnd) anchor = it.anchorAt(scroll)
            if (scroll < it.maxScroll - EDGE) leaveTheEnd()
        }
    }

    /** The screens for the current view, page sizes and layout, showing the one with the place's page. Called under lock. */
    private fun pagedLayout(): PagedLayout? {
        paged?.let { return it }
        if (chapter == null || viewWidth == 0) return null
        return PagedLayout(viewWidth, viewHeight, aspects.toList(), twoPages = mode == ReadingMode.TwoPages, direction = direction).also {
            paged = it
            screen = if (heldAtEnd) it.lastScreen else it.screenOf(anchor.page)
            if (heldAtEnd) anchor = LayoutAnchor(it.screens[screen].first, 0.0)
            if (screen != it.lastScreen) leaveTheEnd()
        }
    }

    /** Whether the view is at the end of the chapter, or null before it has a layout. Called under lock. */
    private fun atEnd(): Boolean? = when (mode) {
        ReadingMode.Continuous -> layout?.let { scroll >= it.maxScroll - EDGE }
        else -> paged?.let { screen == it.lastScreen }
    }

    /**
     * Where a page is drawn: from ([left], [top]) of the view, [width] wide, or across the view when
     * null, and [height] tall. Its rows in view, and near enough to decode ahead, run from
     * [visibleFrom] to [visibleTo] and from [nearFrom] to [nearTo], in view pixels from its top.
     */
    private class Placement(
        val left: Double,
        val top: Double,
        val width: Double?,
        val height: Double,
        val visibleFrom: Double,
        val visibleTo: Double,
        val nearFrom: Double,
        val nearTo: Double,
        val shape: PageShape,
    ) {
        /** Whether any of the page is in view. */
        val visible: Boolean get() = minOf(visibleTo, height) > maxOf(visibleFrom, 0.0)
    }

    /**
     * What a page's bands are cut for: a view of the page [width] × [height] pixels, sharing the
     * pixel budget for what is visible with the other pages of its screen, [share] in all.
     */
    private data class PageShape(val width: Int, val height: Int, val share: Int)

    /**
     * The pages to show, in reading order, and those to keep decoded around them, visible ones
     * included, with where each is drawn, and whether the view is at the end of the chapter.
     */
    private class Arrangement(val visible: List<Int>, val near: Map<Int, Placement>, val atEnd: Boolean)

    /**
     * The pages of the column around the view, each placed on whole view rows. The edge two pages
     * share is rounded once, from the layout's own position for it, so they meet without a gap or
     * a row drawn twice, and every page keeps at least a row. Called under lock.
     */
    private fun columnArrangement(): Arrangement? {
        val layout = layout() ?: return null
        val atEnd = scroll >= layout.maxScroll - EDGE
        // At the end, the view shows the end of the chapter, even when it stops short of it by less than EDGE.
        val top = if (atEnd) layout.maxScroll else scroll
        val shape = PageShape(viewWidth, viewHeight, 1)
        val near = LinkedHashMap<Int, Placement>()
        var pageTop: Double? = null
        for (index in layout.pagesBetween(top - viewHeight / 2.0, top + viewHeight * 2.0)) {
            val from = pageTop ?: wholeRow(layout.top(index) - top)
            val to = maxOf(wholeRow(layout.bottom(index) - top), from + 1)
            near[index] = Placement(0.0, from, null, to - from, -from, viewHeight - from, -viewHeight / 2.0 - from, viewHeight * 2.0 - from, shape)
            pageTop = to
        }
        return Arrangement(layout.pagesBetween(top, top + viewHeight).toList(), near, atEnd)
    }

    /** The whole view row an edge [position] pixels below the view's top is drawn at, rounded as [snapEdge] rounds. */
    private fun wholeRow(position: Double): Double = floor(position + 0.5)

    /** The pages of the screen on show and of the screens on either side. Called under lock. */
    private fun screenArrangement(): Arrangement? {
        val paged = pagedLayout() ?: return null
        val near = LinkedHashMap<Int, Placement>()
        // The screen on show first, then the one the person reads next.
        for (nearby in listOf(screen, screen + 1, screen - 1).filter { it in 0..paged.lastScreen }) {
            val placements = paged.placements(nearby)
            for (placed in placements) {
                val height = placed.height.toDouble()
                near[placed.page] = Placement(
                    placed.left.toDouble(), placed.top.toDouble(), placed.width.toDouble(), height,
                    0.0, if (nearby == screen) height else 0.0, 0.0, height, PageShape(placed.width, placed.height, placements.size),
                )
            }
        }
        return Arrangement(paged.screens[screen].toList(), near, screen == paged.lastScreen)
    }

    /** Starts and stops work for the pages around the view, tells each which bands it needs, and shows the result. */
    private fun refresh() {
        synchronized(lock) {
            if (closed) return
            val chapter = chapter ?: return
            val arrangement = (if (mode == ReadingMode.Continuous) columnArrangement() else screenArrangement()) ?: return
            pages.keys.filter { it !in arrangement.near }.forEach { pages.remove(it)!!.job.cancel() }
            val onShowNeedReading = arrangement.visible.any { index ->
                chapter.canRead(chapter.revision.pages[index]) && index !in failures && pages[index]?.read != true
            }
            // A check would keep the chapter's reads, or a decoder, from pages on show, so it stops, and the next frame that draws the end checks again.
            if (onShowNeedReading && checks != null) {
                checks?.cancel()
                checks = null
                checked = false
            }
            // Until the pages on show have their placements, pages around them wait.
            if (mode != ReadingMode.Continuous) {
                aroundMayStart.value = false
                // An unfinished read of a page no longer on show would keep the chapter's reads from those pages, so it starts over in its turn.
                if (onShowNeedReading) {
                    arrangement.near.keys.filter { it !in arrangement.visible && pages[it]?.reading == true }.forEach { pages.remove(it)!!.job.cancel() }
                }
            }
            for ((index, placement) in arrangement.near) {
                if (hidden) break
                val reference = chapter.revision.pages[index]
                if (!chapter.canRead(reference) || index in failures || (replacingPages && index !in pages)) continue
                val page = pages.getOrPut(index) { PageWork(index, reference, chapter.pages, completion!!.attempt(index), placement.shape) }
                page.want(placement)
            }
            val needed = pages.flatMapTo(HashSet()) { (index, page) -> page.visibleKeys().map { VisibleBand(index, it) } }
            val viewChanged = needed != visibleBands
            visibleBands = needed
            val visible = arrangement.visible
            val shown = visible.map { index -> visiblePage(index, arrangement.near.getValue(index), chapter) }
            val last = chapter.revision.pages.lastIndex
            // A page of the column before the last whose edge rounds to no row of the view draws nothing in it, though its bands and checks still count.
            endShown = !hidden && !replacingPages && arrangement.atEnd && visible.lastOrNull() == last && shown.last().drawsItsLastBandInside(viewWidth, viewHeight) &&
                shown.all {
                    it.isDrawnInside(viewWidth, viewHeight) || (mode == ReadingMode.Continuous && it !== shown.last() && it.drawsNoRowsInside(viewHeight))
                } && visible.all { index ->
                    chapter.canRead(chapter.revision.pages[index]) && index !in failures && pages[index]?.showsWhatIsVisible(lastOfChapter = index == last) == true
                }
            val drawnOrFailed = visible.all { index ->
                !chapter.canRead(chapter.revision.pages[index]) || index in failures || pages[index]?.let { it.failure != null || it.showsWhatIsVisible(lastOfChapter = false) } == true
            }
            aroundMayStart.value = mode == ReadingMode.Continuous || drawnOrFailed
            // A view drawn no longer waits for pixels, and gives the turn on.
            place?.let { waiting ->
                if (drawnOrFailed) {
                    resources.leave(waiting)
                    place = null
                }
            }
            claimRoom(viewChanged)
            val endSettled = arrangement.atEnd && visible.all { index ->
                !chapter.canRead(chapter.revision.pages[index]) || index in failures || pages[index]?.showsWhatIsVisible(lastOfChapter = index == last) == true
            }
            if (endSettled) lookUpBeforeTheReadMark(chapter)
            val waiting = WAITING_FOR_OTHER_WINDOWS.takeIf { place != null || checksWaiting > 0 }
            state.value = ReaderView.Showing(
                shown, notice, problem(chapter), ++frame, mode, direction, endSettled && offersReadMark(chapter),
                claimedPageOffered(), waiting, hides, hidden,
            )
        }
    }

    /**
     * Tells [ReaderResources] what the view needs now: the bands of every page for what is visible,
     * and with them what decoding the most costly of those bands works with. Called under lock, and
     * nothing is told once the session closed or while it is hidden.
     */
    private fun claimRoom(viewChanged: Boolean = false) {
        if (closed || hidden) return
        val visible = visibleBandBytes()
        resources.claim(this, visible, visible + (pages.values.maxOfOrNull { it.mostWorking() } ?: 0L), viewChanged)
    }

    /**
     * The view waits at [waiting] for pixels other views need: it gives back every band, so it holds
     * none while it waits, and no longer counts as drawing the end. The checks stop, and start again
     * once a frame draws the end. Returns the bands to dispose. Called under lock.
     */
    private fun joinLine(waiting: ReaderResources.Place): List<ShownBand> {
        place = waiting
        lineJoins++
        endShown = false
        heldFrame = null
        checks?.cancel()
        checks = null
        checked = false
        return pages.values.flatMap { it.detachAll() }
    }

    /** Whether the view waits in line without the turn. Called under lock. */
    private fun waitsInLine(): Boolean = place?.let { resources.waitsForTurn(it) } == true

    /** Whether a check at the end waits, holding nothing, for pixels other views need. */
    internal val checkWaitsForRoom: Boolean get() = synchronized(lock) { checksWaiting > 0 }

    /**
     * The page, counted from 1, the reader offers to go to, and nothing once saving stopped, the
     * person moved, an acceptance is being checked or the place was taken. Called under lock, which
     * [refresh] only takes while the session is open.
     */
    private fun claimedPageOffered(): Int? =
        claimedOffer?.takeIf { saving && !moved && !acceptingClaim && !jumpedToClaim }?.page?.plus(1)

    /** Withdraws the offer of the other app's place for good, once the person goes elsewhere. Called under lock. */
    private fun withdrawClaimedPlace() {
        claimedOffer = null
        jumpedToClaim = false
        if (notice == CLAIMED_CHANGED || notice == CLAIMED_UNCHECKED) notice = null
    }

    /**
     * Whether the person, at the settled end of [chapter], may mark it read there: it has no file
     * and no complete download, and a page failed, or lacks evidence that neither its own work nor
     * the checks will bring. Of a download, only once the checks of its kept pages are done.
     * Called under lock.
     */
    private fun offersReadMark(chapter: LoadedChapter): Boolean {
        val completion = completion!!
        val origin = chapter.origin
        if (!origin.readsSource || !saving || !arrived || declinedReadMark || marking != null || completion.completed) return false
        // A download's kept pages are checked first, which the first frame that draws the end starts. Once a page failed,
        // its files are only looked up again, which settling at the end starts.
        if (origin is ChapterOrigin.Download && (origin.kept.complete || checks != null || !checked)) return false
        return completion.failedPages.isNotEmpty() || completion.unconfirmedPages.any { index ->
            pages[index]?.settled != false && index !in retried &&
                !(origin is ChapterOrigin.Download && origin.kept.isKept(chapter.revision.pages[index].id))
        }
    }

    /**
     * The pages without evidence that the checks at the end of [chapter] read. Of a source, only
     * those the person asked for again, once their own work no longer reads them. Of a download,
     * those too, and with [withKept] the pages in its files. Called under lock.
     */
    private fun pagesToCheck(chapter: LoadedChapter, completion: ChapterCompletion, withKept: Boolean = !checked): List<Int> =
        completion.unconfirmedPages.filter { index ->
            val retriedAndSettled = index in retried && pages[index]?.settled != false
            when (val origin = chapter.origin) {
                ChapterOrigin.Files -> true
                ChapterOrigin.Source -> retriedAndSettled
                is ChapterOrigin.Download -> (withKept && origin.kept.isKept(chapter.revision.pages[index].id)) || retriedAndSettled
            }
        }

    /** What keeps pages of the chapter from being shown, wherever they are, and what can be done about it. Called under lock. */
    private fun problem(chapter: LoadedChapter): ReaderProblem? {
        if (stale) return null
        unreachable?.let { return ReaderProblem(it.message, it.actions) }
        val failed = chapter.revision.pages.indices.mapNotNull { index ->
            (chapter.unreadable(index) ?: failures[index])?.let { index to it }
        }
        val (first, problem) = failed.firstOrNull() ?: return null
        val message = if (failed.size == 1) "Page ${first + 1}: ${problem.message}" else "${failed.size} pages can't be shown. Page ${first + 1}: ${problem.message}"
        return ReaderProblem(message, failed.flatMapTo(LinkedHashSet()) { it.second.actions })
    }

    /**
     * Reads and decodes, one page at a time, the [pagesToCheck], each in the attempt it is in when
     * its check starts, and then shows the view again so a new frame can complete the chapter. Stops
     * at the first page that fails, except one that does not fit beside the view. Called under lock.
     */
    private fun checkPagesWithoutEvidence(chapter: LoadedChapter, completion: ChapterCompletion) {
        val origin = chapter.origin
        // A download's kept pages are checked once at each arrival, after its files are looked up again.
        val withKept = !checked
        val lookAgain = origin is ChapterOrigin.Download && withKept
        // Of a source, a page is checked once for each retry, also when its own work ends during a check of others.
        if (hidden || checks != null || (checked && origin == ChapterOrigin.Files) || completion.failedPages.isNotEmpty()) return
        if (!lookAgain && pagesToCheck(chapter, completion).isEmpty()) return
        checked = true
        val hidesAtStart = hides
        val joinsAtStart = lineJoins
        checks = pageWork.launch {
            try {
                if (lookAgain) lookUpKeptPages(origin as ChapterOrigin.Download)
                checking.withLock {
                    for (index in synchronized(lock) { pagesToCheck(chapter, completion, withKept) }) {
                        val attempt = synchronized(lock) { completion.attempt(index).takeUnless { completion.isConfirmed(index) } } ?: continue
                        val readable = checkPage(chapter, index, attempt, hidesAtStart, joinsAtStart)
                        val counted = synchronized(lock) { (hides == hidesAtStart && lineJoins == joinsAtStart).also { if (it) retried -= index } }
                        if (!counted || !readable) break
                    }
                }
            } finally {
                val self = currentCoroutineContext()[Job]
                synchronized(lock) { if (checks === self) checks = null }
            }
            refresh()
        }
    }

    /**
     * Looks the files of [chapter]'s download up again once the person settled at its end while a page failed, which
     * keeps the checks from running, so a copy that completed meanwhile offers no read mark. Called under lock.
     */
    private fun lookUpBeforeTheReadMark(chapter: LoadedChapter) {
        val origin = chapter.origin as? ChapterOrigin.Download ?: return
        val completion = completion ?: return
        if (hidden || !saving || !arrived || checked || checks != null || completion.completed || completion.failedPages.isEmpty() || origin.kept.complete) return
        checked = true
        checks = pageWork.launch {
            try {
                lookUpKeptPages(origin)
            } finally {
                val self = currentCoroutineContext()[Job]
                synchronized(lock) { if (checks === self) checks = null }
            }
            refresh()
        }
    }

    /** Looks the download's files up again. When that fails, the pages kept when it was last looked up are checked. */
    private suspend fun lookUpKeptPages(origin: ChapterOrigin.Download) {
        try {
            origin.kept.lookAgain()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // The files known before are still checked, and the source is not asked for the others.
        }
    }

    /**
     * Reads page [index] and decodes the rows that failed in it before, or its first band, in
     * [attempt]. Returns false when the page failed, unless it failed only because it does not fit
     * beside the bands the view needs, which fewer pixels on show may change. A band that does not
     * fit beside what other views claim gives back the decoder slot and waits, holding no pixels and
     * keeping the view drawn. Hiding or joining the line invalidates the check, even after the
     * view shows again or takes its turn.
     */
    private suspend fun checkPage(chapter: LoadedChapter, index: Int, attempt: Int, hidesAtStart: Int, joinsAtStart: Int): Boolean {
        val reference = chapter.revision.pages[index]
        var verified: VerifiedPage? = null
        try {
            val page = resources.readPage(chapter.pages, reference).also { verified = it }
            checkRecordedSize(reference, page)
            val (bands, wanted, reshaped) = synchronized(lock) {
                if (hides != hidesAtStart || lineJoins != joinsAtStart) return true
                val reshaped = takeVerifiedShape(index, attempt, page.image) ?: return true
                val bands = bandsFor(page.image.shownWidth, page.image.shownHeight, PageShape(viewWidth, viewHeight, 1))
                val outstanding = completion!!.outstandingRows(index)
                Triple(bands, if (outstanding.isEmpty()) listOf(0) else outstanding.flatMap { bands.between(it.top.toDouble(), it.bottom.toDouble()) }.distinct(), reshaped)
            }
            if (reshaped) refresh()
            // The bands of [wanted] decoded so far, which a wait for other views' pixels keeps.
            var next = 0
            while (true) {
                // What the next band needs, known once the page's decoder is open.
                var waitedFor = 0L
                try {
                    withDecoder(page, reference) { decoder ->
                        val caller = currentCoroutineContext()
                        while (next < wanted.size) {
                            caller.ensureActive()
                            val band = wanted[next]
                            val rows = SourceRows(bands.top(band), bands.bottom(band))
                            val working = decoder.workingBytes(page.image, bands.pixels(band))
                            val total = bands.bytes(band) + working
                            waitedFor = total
                            val reservation = reserveRoom(total) { checkRoom(total, hidesAtStart, joinsAtStart) }
                                ?: throw CancellationException("The view hid, joined the line or closed.")
                            // Kept outside the decoding call, whose result cancellation would otherwise discard.
                            var decoded: DecodedTile? = null
                            try {
                                withContext(resources.decoding + NonCancellable) {
                                    caller.ensureActive()
                                    decoded = decoder.decodeRows(rows, bands.sample)
                                }
                            } finally {
                                decoded?.dispose?.invoke()
                                reservation.release()
                            }
                            synchronized(lock) {
                                if (hides != hidesAtStart || lineJoins != joinsAtStart) throw CancellationException("The view hid or joined the line.")
                                completion!!.onDecoded(index, attempt, rows)
                            }
                            next++
                        }
                    }
                    return true
                } catch (_: WaitingForOthers) {
                    awaitRoomToCheck(waitedFor, hidesAtStart, joinsAtStart)
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            synchronized(lock) {
                if (hides == hidesAtStart && lineJoins == joinsAtStart && completion!!.onFailed(index, attempt, (failure as? PageDecodeException)?.rows)) {
                    failures[index] = describePage(failure)
                }
            }
            refresh()
            return failure is BudgetExceededException
        } finally {
            withContext(NonCancellable) { verified?.bytes?.close() }
        }
    }

    /**
     * A check of [total] bytes stops if the session closed or the view hid or joined the line
     * since the check started. It waits in the pixel queue if it fits beside the bands the view
     * needs and what other views claim. Otherwise it waits outside the queue.
     *
     * @throws BudgetExceededException when it does not fit beside the bands the view needs.
     */
    private fun checkRoom(total: Long, hidesAtStart: Int, joinsAtStart: Int): Room {
        val needed = synchronized(lock) {
            if (closed || hides != hidesAtStart || lineJoins != joinsAtStart) return Room.Unwanted
            visibleBandBytes() + total
        }
        val capacity = resources.tileBytes.capacity
        if (needed > capacity) throw BudgetExceededException(needed, capacity)
        return if (resources.fitsBesideOthers(this, needed)) Room.Fits else Room.Waits
    }

    /**
     * Waits, holding nothing and saying why, until [checkRoom] no longer says to wait outside the
     * queue, as it judges at each change of [ReaderResources.roomChanges].
     */
    private suspend fun awaitRoomToCheck(total: Long, hidesAtStart: Int, joinsAtStart: Int) {
        synchronized(lock) { checksWaiting++ }
        refresh()
        try {
            resources.awaitRoom { checkRoom(total, hidesAtStart, joinsAtStart).takeUnless { it == Room.Waits } }
        } finally {
            synchronized(lock) { checksWaiting-- }
            refresh()
        }
    }

    /** What a band waiting for pixels may do now, from what the view and other views need then. */
    private enum class Room {
        /** Wait in the queue, since it fits beside the bands the view needs and what other views claim. */
        Fits,

        /** Nothing, since it is no longer wanted. */
        Unwanted,

        /** Wait outside the queue, holding nothing, since what other views claim leaves it no room. */
        Waits,
    }

    /** A band cannot fit beside what other views claim, so it waits without a decoder slot or a place in the queue. */
    private class WaitingForOthers : Exception(null, null, false, false)

    /**
     * Reserves [total] pixel bytes, dropping bands outside the view only if there is no room now.
     * While the reservation waits in the queue, every change of [ReaderResources.roomChanges]
     * asks [decide] again and every session drops bands outside its view. Returns null once the
     * bytes are no longer wanted.
     *
     * @throws WaitingForOthers once they no longer fit beside what other views claim.
     */
    private suspend fun reserveRoom(total: Long, decide: () -> Room): ResourceBudget.Reservation? {
        // Read before deciding, so a change while it decides is seen.
        var seen = resources.roomChanges.value
        when (decide()) {
            Room.Unwanted -> return null
            Room.Waits -> throw WaitingForOthers()
            Room.Fits -> resources.tileBytes.tryReserve(total)?.let { return it }
        }
        // Kept outside the waiting, whose result cancellation would otherwise discard.
        var granted: ResourceBudget.Reservation? = null
        var room = Room.Fits
        synchronized(lock) { visibleWaiting++ }
        try {
            dropBandsOutsideView()
            resources.tileBytes.tryReserve(total)?.let { return it }
            coroutineScope {
                // Queued first, so bands another session decodes ahead from now on are not kept.
                val waiting = launch(start = CoroutineStart.UNDISPATCHED) { granted = resources.tileBytes.reserve(total) }
                val watching = launch {
                    while (true) {
                        seen = resources.roomChanges.first { it != seen }
                        dropBandsOutsideView()
                        val now = decide()
                        if (now != Room.Fits) {
                            room = now
                            waiting.cancel()
                            break
                        }
                    }
                }
                val evicting = if (waiting.isCompleted) null else launch { resources.makeRoomForVisible(this@ReaderSession) }
                waiting.join()
                watching.cancel()
                evicting?.cancel()
            }
        } catch (failure: Throwable) {
            granted?.release()
            throw failure
        } finally {
            synchronized(lock) { visibleWaiting-- }
        }
        if (room == Room.Fits) return granted
        granted?.release()
        if (room == Room.Waits) throw WaitingForOthers()
        return null
    }

    /**
     * Opens [page] for decoding with a decoder slot held, runs [block] with it, and closes it.
     *
     * @throws ChapterChangedException when the image decodes to another size than it records.
     */
    private suspend fun withDecoder(page: VerifiedPage, reference: PageReference, block: suspend (PageDecoder) -> Unit) {
        val caller = currentCoroutineContext()
        val slot = resources.decoders.reserve(1)
        // Kept outside the decoding call, whose result cancellation would otherwise discard.
        var opened: PageDecoder? = null
        try {
            withContext(resources.decoding + NonCancellable) {
                synchronized(lock) {
                    caller.ensureActive()
                    if (waitsInLine()) throw WaitingForOthers()
                }
                opened = try {
                    imaging.open(page.bytes, page.image)
                } catch (failure: Exception) {
                    throw PageDecodeException(null, failure)
                }
            }
            val decoder = opened!!
            if (decoder.width != page.image.shownWidth || decoder.height != page.image.shownHeight) {
                throw ChapterChangedException("${reference.entryName} decodes to another size than it records.")
            }
            block(decoder)
        } finally {
            withContext(NonCancellable) {
                try {
                    opened?.let { decoder -> withContext(resources.decoding) { decoder.close() } }
                } finally {
                    slot.release()
                }
            }
        }
    }

    /** Decodes [rows] at [sample], reporting any failure as one of those rows. */
    private fun PageDecoder.decodeRows(rows: SourceRows, sample: Int): DecodedTile =
        try {
            decode(rows.top, rows.bottom, sample)
        } catch (failure: Exception) {
            throw PageDecodeException(rows, failure)
        }

    /**
     * The height-to-width ratio this page is shown at, as far as the library knows before reading
     * it. A page whose orientation is not recorded yet is laid out upright until it is read.
     */
    private fun PageReference.shownAspect(): Double? = size?.let { size ->
        val orientation = orientation ?: PageOrientation.Normal
        orientation.displayedHeight(size.width, size.height).toDouble() / orientation.displayedWidth(size.width, size.height)
    }

    private fun checkRecordedSize(reference: PageReference, page: VerifiedPage) {
        val recorded = reference.size ?: return
        if (recorded.width != page.image.width || recorded.height != page.image.height) {
            throw ChapterChangedException("${reference.entryName} has another size than when it was added.")
        }
    }

    /** Page [index] as shown at [placement]. */
    private fun visiblePage(index: Int, placement: Placement, chapter: LoadedChapter): VisiblePage {
        val page = pages[index]
        return VisiblePage(
            number = index + 1,
            top = placement.top.toFloat(),
            bottom = (placement.top + placement.height).toFloat(),
            height = placement.height.toFloat(),
            tiles = page?.shownTiles(placement.height).orEmpty(),
            failure = (chapter.unreadable(index) ?: failures[index])?.message ?: page?.failure,
            left = placement.left.toFloat(),
            width = placement.width?.toFloat(),
        )
    }

    /**
     * The bands one page is cut into for a view [viewWidth] × [viewHeight]: each about
     * [targetBytes] once decoded at [sample]. The sample is the largest power of two that keeps
     * the page at least as wide as the view, raised further while the bands covering one view
     * height would need more than [viewBytes], so what is visible always fits the pixel budget.
     */
    private class Bands(val width: Int, val height: Int, viewWidth: Int, viewHeight: Int, targetBytes: Long, viewBytes: Long) {
        val sample: Int = run {
            var sample = 1
            while (width / (sample * 2) >= viewWidth) sample *= 2
            fun visibleBytes(sample: Int): Double =
                4.0 * viewHeight * width.toDouble() * width / (viewWidth.toDouble() * sample * sample) + 2.0 * targetBytes
            while (sample < width && visibleBytes(sample) > viewBytes) sample *= 2
            sample
        }
        val decodedWidth = (width + sample - 1) / sample
        private val rowsBySize = maxOf(1L, targetBytes / (decodedWidth * 4L)) * sample
        val rows: Int = minOf(height.toLong(), rowsBySize, width * MAX_BAND_ASPECT_RATIO).toInt()
        val count = (height + rows - 1) / rows

        fun top(band: Int) = band * rows

        fun bottom(band: Int) = minOf(height, (band + 1) * rows)

        fun pixels(band: Int): Long = decodedWidth.toLong() * ((bottom(band) - top(band) + sample - 1) / sample)

        fun bytes(band: Int): Long = pixels(band) * 4

        /** The bands holding rows of the page from [from] up to [to], in the page's pixels. */
        fun between(from: Double, to: Double): IntRange {
            val first = (from / rows).toInt().coerceIn(0, count - 1)
            val last = (kotlin.math.ceil(to / rows).toInt() - 1).coerceIn(first, count - 1)
            return first..last
        }
    }

    /** Bands for a page of [width] × [height] shown as [shape], with its share of half the pixel budget for what is visible. Called under lock. */
    private fun bandsFor(width: Int, height: Int, shape: PageShape) =
        Bands(width, height, shape.width, shape.height, resources.limits.tileBytesTarget, resources.tileBytes.capacity / 2 / shape.share)

    private data class BandKey(val sample: Int, val band: Int)

    private data class Wanted(val key: BandKey, val visible: Boolean)

    /** A decoded band on show, holding its pixels' reservation until [dispose] releases both once. */
    private class ShownBand(val key: BandKey, val bands: Bands, val decoded: DecodedTile, private val reservation: ResourceBudget.Reservation) {
        fun dispose() {
            if (reservation.release()) decoded.dispose()
        }
    }

    /**
     * What decoding a band works with beside the band, as [workingBytes] counts it: [perPixel] bytes
     * for each decoded pixel and [perDecode] for each decode, as the page's decoder said once opened,
     * and the image's whole-image state.
     */
    private data class DecodingCost(val perPixel: Int, val perDecode: Long) {
        fun of(image: CheckedImage, pixels: Long): Long = pixels * perPixel + perDecode + image.wholeImageBytes

        companion object {
            /** Before a decoder was opened, only the whole-image state is known. */
            val Unknown = DecodingCost(0, 0)
        }
    }

    /** The work for one page around the view, from reading its bytes to the bands on show, until [job] ends. */
    private inner class PageWork(
        private val index: Int,
        private val reference: PageReference,
        private val source: ChapterPages,
        private val attempt: Int,
        private var shape: PageShape,
    ) {
        private val wanted = MutableStateFlow(Demand<List<Wanted>>(emptyList()))

        /** Made under lock after the view last hid, and stopped when it hides again, so what this work finds counts only while this holds. */
        private val hidesAtStart = hides

        /** Some of the page is in view. */
        private val onShow = MutableStateFlow(false)
        private var bands: Bands? = null
        private val shown = HashMap<BandKey, ShownBand>()

        /** The page as read and checked, once it was. */
        private var verifiedImage: CheckedImage? = null

        /** What the page's decoder works with beside each band, once one was opened. */
        private var cost = DecodingCost.Unknown

        /** A band still wanted was decoded while the view waited in line, which holds nothing, so it was not kept. Called under lock. */
        private var droppedInLine = false
        var failure: String? = null
            private set

        /** Reading the page started and has not finished. Called under lock. */
        var reading = false
            private set

        /** The page failed, or the bands it needed at first are decoded, apart from any skipped for lack of room. Called under lock. */
        val settled: Boolean get() = decodedOnce || failure != null
        private var decodedOnce = false

        /** Reading the page finished, or the page failed. Called under lock. */
        val read: Boolean get() = bands != null || failure != null
        val job: Job = pageWork.launch { run() }

        /** Sets the bands that the page needs at [placement], visible ones first. Called under lock. */
        fun want(placement: Placement) {
            shape = placement.shape
            onShow.value = placement.visible
            var image = bands ?: return
            val resized = bandsFor(image.width, image.height, shape)
            // Bands decoded for the same sample stay valid, including those still being decoded.
            if (resized.sample != image.sample) {
                image = resized
                bands = image
            }
            val scale = image.height / placement.height
            fun range(from: Double, to: Double): IntRange {
                val start = from.coerceAtLeast(0.0) * scale
                val end = to.coerceAtMost(placement.height) * scale
                return if (end <= start) IntRange.EMPTY else image.between(start, end)
            }
            val visible = range(placement.visibleFrom, placement.visibleTo)
            val around = range(placement.nearFrom, placement.nearTo)
            wanted.publish(
                visible.map { Wanted(BandKey(image.sample, it), visible = true) } +
                    around.filter { it !in visible }.map { Wanted(BandKey(image.sample, it), visible = false) },
            )
        }

        /**
         * The bands on show at the current reduction, placed in view pixels on a page [pageHeight]
         * tall. A row shared by two bands is placed once, so both bands end at the very same edge,
         * and the page's last row ends at its height. Called under lock.
         */
        fun shownTiles(pageHeight: Double): List<PageTile> {
            val image = bands ?: return emptyList()
            val scale = pageHeight / image.height
            fun edge(row: Int): Float = (if (row == image.height) pageHeight else row * scale).toFloat()
            return shown.values
                .filter { it.key.sample == image.sample }
                .sortedBy { it.key.band }
                .map { band -> PageTile(band.decoded.image, edge(band.bands.top(band.key.band)), edge(band.bands.bottom(band.key.band))) }
        }

        /** The bands this page needs for what is visible now, none once it failed. Called under lock. */
        fun visibleKeys(): List<BandKey> {
            val image = bands?.takeIf { failure == null } ?: return emptyList()
            return wanted.value.needs.filter { it.visible && it.key.sample == image.sample }.map { it.key }
        }

        /**
         * Whether every band this page needs for what is visible now is on show, and for the
         * [lastOfChapter] page, its last band among them. Called under lock.
         */
        fun showsWhatIsVisible(lastOfChapter: Boolean): Boolean {
            val image = bands?.takeIf { failure == null } ?: return false
            val keys = visibleKeys()
            return keys.all { it in shown } && (!lastOfChapter || keys.any { image.bottom(it.band) == image.height })
        }

        /** Bytes of the bands this page needs for what is visible now, none once it failed. Called under lock. */
        fun visibleBytes(): Long {
            val image = bands ?: return 0
            return visibleKeys().sumOf { image.bytes(it.band) }
        }

        /** What decoding the band [key] works with beside it, as far as is known. Called under lock. */
        private fun working(key: BandKey): Long {
            val image = verifiedImage ?: return 0
            val bands = bands ?: return 0
            return cost.of(image, bands.pixels(key.band))
        }

        /** The most that decoding any band this page needs for what is visible works with beside it. Called under lock. */
        fun mostWorking(): Long = visibleKeys().maxOfOrNull { working(it) } ?: 0

        /** Takes every band on show off this page for disposal and starts its decoding again, which waits while the view waits in line. Called under lock. */
        fun detachAll(): List<ShownBand> {
            if (shown.isEmpty()) return emptyList()
            val detached = shown.values.toList()
            shown.clear()
            wanted.value = Demand(wanted.value.needs)
            return detached
        }

        /** Takes the bands on show that are not visible now off this page, to make room for one that is, and returns them for disposal. Called under lock. */
        fun detachHidden(): List<ShownBand> {
            val visible = wanted.value.needs.filter { it.visible }.mapTo(HashSet()) { it.key }
            return shown.keys.filter { it !in visible }.map { shown.remove(it)!! }
        }

        /** Waits while the page is out of view and pages around the view may not start yet. */
        private suspend fun awaitTurn() {
            combine(onShow, aroundMayStart) { shown, mayStart -> shown || mayStart }.first { it }
        }

        /** Waits for [awaitTurn], and starts [reading] only if it is still this page's turn once the lock is held. */
        private suspend fun awaitTurnToRead() {
            while (true) {
                awaitTurn()
                synchronized(lock) {
                    if (onShow.value || aroundMayStart.value) {
                        reading = true
                        return
                    }
                }
            }
        }

        private suspend fun run() {
            var verified: VerifiedPage? = null
            try {
                awaitTurnToRead()
                val page = resources.readPage(source, reference).also { verified = it }
                val image = page.image
                checkRecordedSize(reference, page)
                val current = synchronized(lock) {
                    reading = false
                    // A read the session stopped no longer counts, since the page's next work reads it again.
                    (this@ReaderSession.pages[index] === this && takeVerifiedShape(index, attempt, image) != null).also { current ->
                        if (current) {
                            bands = bandsFor(image.shownWidth, image.shownHeight, shape)
                            verifiedImage = image
                        }
                    }
                }
                if (!current) return
                refresh()
                wanted.collectLatest {
                    decode(page, it.needs)
                    finishFirstDecode()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val detached = synchronized(lock) {
                    val problem = describePage(failure)
                    reading = false
                    this.failure = problem.message
                    if (hides == hidesAtStart && completion!!.onFailed(index, attempt, (failure as? PageDecodeException)?.rows)) failures[index] = problem
                    shown.values.toList().also { shown.clear() }
                }
                showThenDispose(detached)
            } finally {
                withContext(NonCancellable) {
                    try {
                        synchronized(lock) { shown.values.toList().also { shown.clear() } }.forEach { it.dispose() }
                    } finally {
                        verified?.bytes?.close()
                    }
                }
            }
        }

        /** This page is [settled]. In a chapter from a source, one left without evidence decides what the end offers, so the view is shown again. */
        private fun finishFirstDecode() {
            val undecided = synchronized(lock) {
                if (decodedOnce) return
                decodedOnce = true
                chapter?.origin?.readsSource == true && !completion!!.isConfirmed(index)
            }
            if (undecided) refresh()
        }

        /**
         * Drops the bands no longer [wanted], then decodes the missing ones with a decoder slot held
         * throughout. While the view waits in line without the turn, it waits first, holding
         * nothing, and once the view is in line before any band, visible or not, it gives the slot
         * back to wait there.
         */
        private suspend fun decode(page: VerifiedPage, wanted: List<Wanted>) {
            val (unwanted, missing) = synchronized(lock) {
                val keys = wanted.mapTo(HashSet()) { it.key }
                shown.keys.filter { it !in keys }.map { shown.remove(it)!! } to wanted.filter { it.key !in shown }
            }
            if (unwanted.isNotEmpty()) showThenDispose(unwanted)
            if (missing.isEmpty()) return
            if (missing.none { it.visible }) awaitTurn()
            while (true) {
                awaitTurnInLine()
                val left = synchronized(lock) { wanted.filter { it.key !in shown } }
                if (left.isEmpty()) return
                try {
                    withDecoder(page, reference) { decoder ->
                        synchronized(lock) { cost = DecodingCost(decoder.extraBytesPerPixel, decoder.extraBytesPerDecode) }
                        for (band in left) {
                            currentCoroutineContext().ensureActive()
                            decodeBand(decoder, page, band)
                        }
                    }
                    // Bands that ended while the view waited in line were not kept, so they are decoded again on its turn.
                    if (!synchronized(lock) { droppedInLine.also { droppedInLine = false } }) return
                } catch (_: WaitingForOthers) {
                    // The view waits in line, and decodes again on its turn.
                }
            }
        }

        /**
         * Waits, holding nothing, while the view waits in line without the turn. At each change it
         * judges again, from the view as it is then, whether the bands this page needs for what is
         * visible can still fit beside the bands the view needs at all.
         *
         * @throws BudgetExceededException once they cannot.
         */
        private suspend fun awaitTurnInLine() {
            resources.awaitRoom {
                val needed = synchronized(lock) {
                    if (!waitsInLine()) return@awaitRoom Unit
                    visibleBandBytes() + mostWorking()
                }
                val capacity = resources.tileBytes.capacity
                if (needed > capacity) throw BudgetExceededException(needed, capacity)
                null
            }
        }

        /**
         * Decodes one band once room for it is reserved: the band, what [decoder] works with while
         * making it, and any state the decoder needs for the whole image.
         *
         * A visible band tries free room before dropping hidden bands. It waits for room only when it fits
         * beside the bands the view needs, which stay on show, and otherwise fails the page with
         * [BudgetExceededException]. A band near the view is skipped when there is no room now. A
         * band decoded after the view moved on is kept only if it is still wanted, and a hidden one
         * only while no visible band waits for room; otherwise it is disposed.
         *
         * @throws WaitingForOthers when the view waits in line without the turn, before any band.
         */
        private suspend fun decodeBand(decoder: PageDecoder, page: VerifiedPage, band: Wanted) {
            val joinsAtStart: Int
            val bands = synchronized(lock) {
                if (waitsInLine()) throw WaitingForOthers()
                joinsAtStart = lineJoins
                bands?.takeIf { it.sample == band.key.sample }
            } ?: return
            val bytes = bands.bytes(band.key.band)
            val working = decoder.workingBytes(page.image, bands.pixels(band.key.band))
            val total = bytes + working
            val reservation = if (band.visible) {
                admitVisible(band.key, total, working) ?: return
            } else synchronized(lock) {
                if (lineJoins != joinsAtStart) throw WaitingForOthers()
                resources.tileBytes.tryReserve(total) ?: return
            }
            // Kept outside the decoding call, whose result cancellation would otherwise discard.
            var decoded: DecodedTile? = null
            val rows = SourceRows(bands.top(band.key.band), bands.bottom(band.key.band))
            try {
                // A decode cannot be interrupted, so cancellation waits for it to finish.
                withContext(resources.decoding + NonCancellable) {
                    synchronized(lock) { if (lineJoins != joinsAtStart) throw WaitingForOthers() }
                    decoded = decoder.decodeRows(rows, bands.sample)
                }
            } finally {
                val result = decoded
                if (result == null) {
                    reservation.release()
                } else {
                    val shownBand = ShownBand(band.key, bands, result, reservation.keep(bytes))
                    val stored = synchronized(lock) {
                        val unhidden = hides == hidesAtStart && !hidden
                        val joined = lineJoins != joinsAtStart
                        if (unhidden && !joined) completion!!.onDecoded(index, attempt, rows)
                        // Register before checking contention so a concurrent sweep either finds us or we see the waiter.
                        if (unhidden && !closed && !joined) resources.holdsBands(this@ReaderSession)
                        val current = wanted.value.needs.firstOrNull { it.key == band.key }
                        val roomToKeep = current?.visible == true || (visibleWaiting == 0 && !resources.tileBytes.isContended)
                        val wantedNow = unhidden && !closed && this.bands?.sample == bands.sample && current != null
                        val keep = wantedNow && !joined && roomToKeep
                        if (keep) shown.put(band.key, shownBand)?.dispose()
                        if (wantedNow && joined && current?.visible == true) droppedInLine = true
                        keep
                    }
                    if (stored) refresh() else shownBand.dispose()
                }
            }
        }

        /**
         * Reserves [total] bytes for the visible band [key], whose decoding works with [working] of
         * them, once the bands the view needs and that decoding fit the pixel budget together, beside
         * what other views claim.
         *
         * While it waits, every change of [ReaderResources.roomChanges] drops hidden bands again and
         * judges again what it may do. A band that no longer fits beside the bands the view needs
         * fails the page with [BudgetExceededException], one no longer wanted on show returns null
         * without waiting further, since the page then decodes what it wants instead, and one that
         * does not fit beside what other views claim puts the view in line.
         *
         * @throws WaitingForOthers when the view waits in line.
         */
        private suspend fun admitVisible(key: BandKey, total: Long, working: Long): ResourceBudget.Reservation? =
            reserveRoom(total) { visibleRoom(key, working) }

        /**
         * Says what the visible band [key] may do: nothing once it is no longer wanted on show, wait in
         * the queue while it fits beside the bands the view needs and what other views claim, and
         * otherwise wait in line. A view that joins the line gives back every band.
         *
         * @throws BudgetExceededException when it is wanted, but the bands the view needs and
         *   [working] bytes for decoding it do not fit the pixel budget together.
         */
        private fun visibleRoom(key: BandKey, working: Long): Room {
            val capacity = resources.tileBytes.capacity
            val given = synchronized(lock) {
                if (closed || hidden || this@ReaderSession.pages[index] !== this || key !in visibleKeys()) return Room.Unwanted
                val needed = visibleBandBytes() + working
                if (needed > capacity) throw BudgetExceededException(needed, capacity)
                // The line judges the view by what it needs now.
                claimRoom()
                val waiting = resources.admit(this@ReaderSession, needed) ?: return Room.Fits
                if (waiting === place) return Room.Waits
                joinLine(waiting)
            }
            showThenDispose(given)
            return Room.Waits
        }
    }

    /** Drops the bands held outside the view, for a visible band of this session or another that waits for room. Takes only this session's lock. */
    internal fun dropBandsOutsideView() {
        val hidden = synchronized(lock) { if (closed) emptyList() else pages.values.flatMap { it.detachHidden() } }
        if (hidden.isNotEmpty()) showThenDispose(hidden)
    }

    /** Shows the view without [detached] bands, which no page holds any more, before releasing them, so the view never shows released pixels. */
    private fun showThenDispose(detached: List<ShownBand>) {
        try {
            refresh()
        } finally {
            detached.forEach { it.dispose() }
        }
    }

    private fun LoadedChapter.unreadable(index: Int): PageProblem? = when {
        canRead(revision.pages[index]) -> null
        revision.pages[index].failure != null -> PageProblem("This page couldn't be read when it was added.", RESCAN)
        else -> PageProblem("This page was added before Renkan could check it. Rescan your library to show it.", RESCAN)
    }

    private fun describeOpening(failure: Exception): PageProblem = when (failure) {
        is SourceFailure -> describeSource(failure)
        is DownloadUnavailableException -> PageProblem(
            if (failure.listed) "This download can't be read on this device. Sources aren't available here."
            else "This chapter's source no longer lists it, and its whole download can't be read on this device now.",
            RETRY,
        )
        is ChapterUnavailableException, is IOException ->
            PageProblem("Renkan can't open this chapter's file. Rescan your library or relink the chapter.", REACH)
        else -> PageProblem("This chapter can't be opened.", RETRY)
    }

    /**
     * Offers [ReaderAction.Retry] unless the source can't do this on this device at all. An unavailable source or a
     * refused image may pass while the reader stays open, as a file that couldn't be read for a moment or an image
     * address that expired, so those keep it, unlike on the source screens.
     */
    private fun describeSource(failure: SourceFailure): PageProblem {
        val problem = failure.sourceProblem()
        val lasting = problem.status == SourceStatus.Unsupported || problem == SourceProblem.PermissionDenied
        return PageProblem(problem.explanation(), if (lasting) emptySet() else RETRY)
    }

    private fun describePage(failure: Exception): PageProblem = when (failure) {
        is SourceFailure -> describeSource(failure)
        is BudgetExceededException -> PageProblem("This page is too large to show on this device.", RETRY)
        is PageStorageException -> PageProblem("There isn't enough storage to show this page.", RETRY)
        else -> when (chapter?.origin) {
            is ChapterOrigin.Download -> describeDownloadedPage(failure)
            ChapterOrigin.Source -> describeSourcePage(failure)
            else -> describeFilePage(failure)
        }
    }

    /** A downloaded page whose file no longer holds what was kept is downloaded again, never asked of the source here. */
    private fun describeDownloadedPage(failure: Exception): PageProblem = when (failure) {
        is StoredPageException -> PageProblem("This downloaded page is damaged.", DOWNLOAD_AGAIN)
        is StoredPageUnreadableException -> PageProblem("This device couldn't read the downloaded page. Try again.", RETRY)
        is PageNotDownloadedException -> PageProblem("This page wasn't downloaded, and its source can't be asked for it now.", RETRY)
        else -> describeSourcePage(failure)
    }

    private fun describeSourcePage(failure: Exception): PageProblem = when (failure) {
        is ChapterChangedException -> PageProblem(
            "This chapter's pages changed at their source. Using the new pages starts it again from its first page.",
            setOf(ReaderAction.Retry, ReaderAction.UseNewPages),
        )
        is PageReadException, is ChapterContainerException -> PageProblem("The source sent a damaged or incomplete page.", RETRY)
        is PageDecodeException -> PageProblem("This page can't be decoded.", RETRY)
        is IOException -> PageProblem("The connection to the source broke off.", RETRY)
        else -> PageProblem("This page can't be shown.", RETRY)
    }

    private fun describeFilePage(failure: Exception): PageProblem = when (failure) {
        is ChapterChangedException -> PageProblem("This page is missing or changed since it was added. Retry once it's back, or rescan your library to update it.", RETRY + RESCAN)
        is PageReadException -> PageProblem("This page can't be read.", RETRY + RESCAN)
        is PageDecodeException -> PageProblem("This page can't be decoded.", RETRY + RESCAN)
        is IOException -> PageProblem("Renkan couldn't read this page.", REACH)
        else -> PageProblem("This page can't be shown.", RETRY)
    }

    /** Why a page or the chapter cannot be shown, and what can be done about it. */
    private class PageProblem(val message: String, val actions: Set<ReaderAction>)

    /** Decoding the page failed, in [rows] when it failed for a band and not while opening the image. */
    private class PageDecodeException(val rows: SourceRows?, cause: Exception) : Exception(cause.message, cause)

    private companion object {
        const val CHANGED = "This chapter changed in your library, so your place isn't saved. Go back and open it again."
        const val RESET = "Your reading progress for this chapter was reset, so your place isn't saved. Go back and open it again."
        const val NOT_SAVED = "Your place couldn't be saved."
        const val NOT_MARKED = "This chapter couldn't be marked as read. Try again."
        const val WAITING_FOR_OTHER_WINDOWS = "Waiting for image memory that other reader windows use. Close, minimize or shrink one of them."
        const val CLAIMED_CHANGED = "This chapter changed, so Renkan can't go to that page."
        const val CLAIMED_UNCHECKED = "Renkan couldn't check that page, so the view stays here."

        // A very narrow image can fit the byte budget yet lose rows when scaled on the canvas.
        // Limit each band's height in page widths so its cut points stay fixed across resizes.
        const val MAX_BAND_ASPECT_RATIO = 512L

        /** How far from the end, in view pixels, still counts as the end. */
        const val EDGE = 0.5

        val RETRY = setOf(ReaderAction.Retry)
        val DOWNLOAD_AGAIN = setOf(ReaderAction.DownloadAgain, ReaderAction.Retry)
        val RESCAN = setOf(ReaderAction.Rescan)
        val REACH = setOf(ReaderAction.Retry, ReaderAction.Relink, ReaderAction.Rescan)
    }
}
