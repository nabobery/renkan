package app.renkan.reader

import app.renkan.library.index.ChapterChangedException
import app.renkan.library.index.ChapterPages
import app.renkan.library.index.PageReadException
import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.ManifestRevision
import app.renkan.library.storage.ManifestRevisionId
import app.renkan.library.storage.PageAnchor
import app.renkan.library.storage.PageReference
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.library.storage.ReadingPosition
import app.renkan.library.storage.ReadingPositionUpdate
import java.io.IOException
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What opening a chapter found: its current [revision], the [start] to restore in it, and its
 * [pages]. Saves carry [generation] and the revision, so the library refuses them once either is
 * out of date.
 */
internal class LoadedChapter(
    val chapterId: ChapterId,
    val generation: Long,
    val revision: ManifestRevision,
    val start: PageAnchor?,
    val pages: ChapterPages,
)

/** The library cannot reach a chapter's file or folder. */
internal class ChapterUnavailableException(message: String) : IOException(message)

/**
 * One chapter shown as a single column, as [ChapterReader] describes.
 *
 * The point at the top of the view, as a page and a part of its height, is the place. Laying the
 * pages out again for another view size, or once a page's size is known, keeps that place, so
 * nothing moves under the person. Only [scrollBy] changes it, and [settle] then saves it once.
 *
 * Pages near the view are read once into private bytes and decoded on background threads in
 * full-width bands, never as a whole image, at the largest power-of-two reduction that keeps them
 * at least as wide as the view. Every page open for decoding, every byte kept and every band holds
 * a reservation of the process-wide [ReaderResources], and each is released once: when the page
 * leaves the area around the view, when a band is no longer needed, or when the session closes.
 *
 * A visible band waits for room only when the bands the view needs and the band's decoding fit
 * the pixel budget together, so it waits for work in progress and never for bands that stay on
 * show. A page that cannot fit that way says it is too large instead. Whenever the bands the view
 * needs change while a band waits, including when a band decoded ahead comes into view, the wait
 * is checked again in the same way.
 */
class ReaderSession internal constructor(
    override val title: String,
    private val resources: ReaderResources,
    private val imaging: PageImaging,
    scope: CoroutineScope,
    private val load: suspend () -> LoadedChapter,
    private val save: suspend (ReadingPositionUpdate) -> Unit,
) : ChapterReader {

    private val state = MutableStateFlow<ReaderView>(ReaderView.Opening)
    override val view: StateFlow<ReaderView> = state.asStateFlow()

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val work = CoroutineScope(scope.coroutineContext + job)

    // Everything below is guarded by lock.
    private val lock = Any()
    private var chapter: LoadedChapter? = null
    private var aspects: Array<Double?> = emptyArray()
    private var viewWidth = 0
    private var viewHeight = 0
    private var layout: ContinuousLayout? = null
    private var scroll = 0.0
    private var anchor = LayoutAnchor(0, 0.0)
    private var moved = false
    private var furthest: LayoutAnchor? = null
    private var notice: String? = null
    private var saving = true
    private var closed = false
    private val pages = HashMap<Int, PageWork>()

    /** Visible bands waiting for room. While any wait, bands decoded ahead of the view are not kept. */
    private var visibleWaiting = 0

    /** The bands every page needs for what is visible now, set by [refresh], which visible bands waiting for room watch. */
    private val visibleBands = MutableStateFlow(Demand<Set<VisibleBand>>(emptySet()))
    private val closeFinished = CompletableDeferred<Unit>()

    private val saves = Channel<ReadingPositionUpdate>(Channel.CONFLATED)
    private val loading = work.launch { open() }
    private val saver = work.launch {
        for (update in saves) {
            try {
                save(update)
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: LibraryStaleStateException) {
                stopSaving(CHANGED)
            } catch (_: Exception) {
                synchronized(lock) { notice = NOT_SAVED }
                refresh()
            }
        }
    }

    override fun setViewport(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(lock) {
            if (width == viewWidth && height == viewHeight) return
            viewWidth = width
            viewHeight = height
            layout = null
        }
        refresh()
    }

    override fun scrollBy(delta: Float): Float {
        val moved = synchronized(lock) {
            val layout = layout() ?: return 0f
            val to = (scroll + delta).coerceIn(0.0, layout.maxScroll)
            val by = to - scroll
            if (by == 0.0) return 0f
            scroll = to
            anchor = layout.anchorAt(to)
            this.moved = true
            by
        }
        refresh()
        return moved.toFloat()
    }

    override fun settle() {
        val update = synchronized(lock) {
            val chapter = chapter
            if (!moved || !saving || closed || chapter == null) return
            moved = false
            val reached = furthest?.takeIf { it.isAfter(anchor) } ?: anchor
            furthest = reached
            val position = ReadingPosition(
                PageAnchor(chapter.revision.pages[anchor.page].id, anchor.offset),
                ReadingMode.Continuous,
                ReadingDirection.TopToBottom,
            )
            ReadingPositionUpdate(
                chapter.chapterId,
                chapter.generation,
                chapter.revision.id,
                position,
                PageAnchor(chapter.revision.pages[reached.page].id, reached.offset),
            )
        }
        saves.trySend(update)
    }

    /** The chapter and the revision of it on show, once it is open. */
    internal val shownRevision: Pair<ChapterId, ManifestRevisionId>?
        get() = synchronized(lock) { chapter?.let { it.chapterId to it.revision.id } }

    /** The library now holds other pages for this chapter, so places in these pages are no longer saved. */
    fun markChanged() = stopSaving(CHANGED)

    /**
     * Stops reading pages, takes the bands off the view, waits for decoding in progress, including
     * that of pages that already left the view, saves the last settled place, and releases
     * everything the session holds. Waits for a save in progress, never for later input. Every
     * call returns only once closing finished.
     */
    suspend fun close() {
        val first = synchronized(lock) {
            if (closed) {
                false
            } else {
                closed = true
                pages.clear()
                (state.value as? ReaderView.Showing)?.let { shown -> state.value = shown.copy(pages = shown.pages.map { it.copy(tiles = emptyList()) }) }
                true
            }
        }
        if (!first) return closeFinished.await()
        try {
            withContext(NonCancellable) {
                loading.cancelAndJoin()
                // Pages that left the view are no longer listed, but their work may still be running.
                val pageWork = job.children.filter { it !== saver }.toList()
                pageWork.forEach { it.cancel() }
                try {
                    synchronized(lock) { chapter }?.pages?.close()
                } catch (_: IOException) {
                    // Nothing is read from the pages any more, and closing released what it could.
                } finally {
                    pageWork.joinAll()
                    saves.close()
                    saver.join()
                    job.cancel()
                }
            }
        } finally {
            closeFinished.complete(Unit)
        }
    }

    private suspend fun open() {
        val loaded = try {
            load()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            state.value = ReaderView.Failed(describeOpening(failure))
            return
        }
        synchronized(lock) {
            if (closed) {
                loaded.pages.close()
                return
            }
            if (loaded.revision.pages.isEmpty()) {
                loaded.pages.close()
                state.value = ReaderView.Failed("This chapter has no pages.")
                return
            }
            chapter = loaded
            aspects = loaded.revision.pages.map { page -> page.size?.let { it.height.toDouble() / it.width } }.toTypedArray()
            anchor = loaded.start
                ?.let { start -> loaded.revision.pages.indexOfFirst { it.id == start.pageId }.takeIf { it >= 0 }?.let { LayoutAnchor(it, start.offset) } }
                ?: LayoutAnchor(0, 0.0)
        }
        refresh()
    }

    private fun stopSaving(message: String) {
        synchronized(lock) {
            saving = false
            notice = message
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

    /** The layout for the current view and page sizes, with the place restored in it. Called under lock. */
    private fun layout(): ContinuousLayout? {
        layout?.let { return it }
        if (chapter == null || viewWidth == 0) return null
        return ContinuousLayout(viewWidth, viewHeight, aspects.toList()).also {
            layout = it
            scroll = it.scrollFor(anchor)
        }
    }

    /** Starts and stops work for the pages around the view, tells each which bands it needs, and shows the result. */
    private fun refresh() {
        synchronized(lock) {
            if (closed) return
            val chapter = chapter ?: return
            val layout = layout() ?: return
            val top = scroll
            val bottom = scroll + viewHeight
            val visible = layout.pagesBetween(top, bottom)
            val around = layout.pagesBetween(top - viewHeight / 2.0, bottom + viewHeight)
            pages.keys.filter { it !in around }.forEach { pages.remove(it)!!.job.cancel() }
            for (index in around) {
                val reference = chapter.revision.pages[index]
                if (reference.cannotBeShown() != null) continue
                val page = pages.getOrPut(index) { PageWork(index, reference, chapter.pages) }
                page.want(layout, top, bottom)
            }
            visibleBands.publish(pages.flatMapTo(HashSet()) { (index, page) -> page.visibleKeys().map { VisibleBand(index, it) } })
            state.value = ReaderView.Showing(visible.map { index -> visiblePage(index, layout, chapter) }, notice)
        }
    }

    private fun visiblePage(index: Int, layout: ContinuousLayout, chapter: LoadedChapter): VisiblePage {
        val page = pages[index]
        return VisiblePage(
            number = index + 1,
            top = (layout.top(index) - scroll).toFloat(),
            height = layout.height(index).toFloat(),
            tiles = page?.shownTiles(layout).orEmpty(),
            failure = chapter.revision.pages[index].cannotBeShown() ?: page?.failure,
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
        val rows: Int = (maxOf(1L, targetBytes / (decodedWidth * 4L)) * sample).coerceAtMost(height.toLong()).toInt()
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

    /** Bands for a page of [width] × [height] in the current view, with half the pixel budget for what is visible. Called under lock. */
    private fun bandsFor(width: Int, height: Int) =
        Bands(width, height, viewWidth, viewHeight, resources.limits.tileBytesTarget, resources.tileBytes.capacity / 2)

    private data class BandKey(val sample: Int, val band: Int)

    private data class Wanted(val key: BandKey, val visible: Boolean)

    /** A decoded band on show, holding its pixels' reservation until [dispose] releases both once. */
    private class ShownBand(val key: BandKey, val bands: Bands, val decoded: DecodedTile, private val reservation: ResourceBudget.Reservation) {
        fun dispose() {
            if (reservation.release()) decoded.dispose()
        }
    }

    /** The work for one page around the view, from reading its bytes to the bands on show, until [job] ends. */
    private inner class PageWork(private val index: Int, private val reference: PageReference, private val source: ChapterPages) {
        private val wanted = MutableStateFlow(Demand<List<Wanted>>(emptyList()))
        private var bands: Bands? = null
        private val shown = HashMap<BandKey, ShownBand>()
        var failure: String? = null
            private set
        val job: Job = work.launch { run() }

        /** Sets the bands that the view from [top] to [bottom] needs, visible ones first. Called under lock. */
        fun want(layout: ContinuousLayout, top: Double, bottom: Double) {
            var image = bands ?: return
            val resized = bandsFor(image.width, image.height)
            // Bands decoded for the same sample stay valid, including those still being decoded.
            if (resized.sample != image.sample) {
                image = resized
                bands = image
            }
            val pageTop = layout.top(index)
            val scale = image.height / layout.height(index)
            fun range(from: Double, to: Double): IntRange {
                val start = (from - pageTop).coerceAtLeast(0.0) * scale
                val end = (to - pageTop).coerceAtMost(layout.height(index)) * scale
                return if (end <= start) IntRange.EMPTY else image.between(start, end)
            }
            val visible = range(top, bottom)
            val around = range(top - viewHeight / 2.0, bottom + viewHeight)
            wanted.publish(
                visible.map { Wanted(BandKey(image.sample, it), visible = true) } +
                    around.filter { it !in visible }.map { Wanted(BandKey(image.sample, it), visible = false) },
            )
        }

        /** The bands on show at the current reduction, placed in view pixels. Called under lock. */
        fun shownTiles(layout: ContinuousLayout): List<PageTile> {
            val scale = layout.height(index) / (bands?.height ?: return emptyList())
            return shown.values
                .filter { it.key.sample == bands?.sample }
                .sortedBy { it.key.band }
                .map { band ->
                    val top = band.bands.top(band.key.band)
                    PageTile(band.decoded.image, (top * scale).toFloat(), ((band.bands.bottom(band.key.band) - top) * scale).toFloat())
                }
        }

        /** The bands this page needs for what is visible now, none once it failed. Called under lock. */
        fun visibleKeys(): List<BandKey> {
            val image = bands?.takeIf { failure == null } ?: return emptyList()
            return wanted.value.needs.filter { it.visible && it.key.sample == image.sample }.map { it.key }
        }

        /** Bytes of the bands this page needs for what is visible now, none once it failed. Called under lock. */
        fun visibleBytes(): Long {
            val image = bands ?: return 0
            return visibleKeys().sumOf { image.bytes(it.band) }
        }

        /** Takes the bands on show that are not visible now off this page, to make room for one that is, and returns them for disposal. Called under lock. */
        fun detachHidden(): List<ShownBand> {
            val visible = wanted.value.needs.filter { it.visible }.mapTo(HashSet()) { it.key }
            return shown.keys.filter { it !in visible }.map { shown.remove(it)!! }
        }

        private suspend fun run() {
            var verified: VerifiedPage? = null
            try {
                val page = resources.readPage(source, reference).also { verified = it }
                val image = page.image
                val recorded = reference.size
                if (recorded != null && (recorded.width != image.width || recorded.height != image.height)) {
                    throw ChapterChangedException("${reference.entryName} has another size than when it was added.")
                }
                synchronized(lock) {
                    if (recorded == null) {
                        aspects[index] = image.height.toDouble() / image.width
                        layout = null
                    }
                    bands = bandsFor(image.width, image.height)
                }
                refresh()
                wanted.collectLatest { decode(page, it.needs) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val detached = synchronized(lock) {
                    this.failure = describePage(failure)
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

        /** Drops the bands no longer [wanted], then decodes the missing ones with a decoder slot held throughout. */
        private suspend fun decode(page: VerifiedPage, wanted: List<Wanted>) {
            val (unwanted, missing) = synchronized(lock) {
                val keys = wanted.mapTo(HashSet()) { it.key }
                shown.keys.filter { it !in keys }.map { shown.remove(it)!! } to wanted.filter { it.key !in shown }
            }
            if (unwanted.isNotEmpty()) showThenDispose(unwanted)
            if (missing.isEmpty()) return
            val slot = resources.decoders.reserve(1)
            // Kept outside the decoding call, whose result cancellation would otherwise discard.
            var opened: PageDecoder? = null
            try {
                withContext(resources.decoding + NonCancellable) { opened = imaging.open(page.bytes, page.image) }
                val decoder = opened!!
                if (decoder.width != page.image.width || decoder.height != page.image.height) {
                    throw ChapterChangedException("${reference.entryName} decodes to another size than it records.")
                }
                for (band in missing) {
                    currentCoroutineContext().ensureActive()
                    decodeBand(decoder, page, band)
                }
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

        /**
         * Decodes one band once room for it is reserved: the band, what [decoder] works with while
         * making it, and any state the decoder needs for the whole image.
         *
         * For a visible band, hidden bands are dropped first. It waits for room only when it fits
         * beside the bands the view needs, which stay on show, and otherwise fails the page with
         * [BudgetExceededException]. A band near the view is skipped when there is no room now. A
         * band decoded after the view moved on is kept only if it is still wanted, and a hidden one
         * only while no visible band waits for room; otherwise it is disposed.
         */
        private suspend fun decodeBand(decoder: PageDecoder, page: VerifiedPage, band: Wanted) {
            val bands = synchronized(lock) { bands?.takeIf { it.sample == band.key.sample } } ?: return
            val bytes = bands.bytes(band.key.band)
            val working = bands.pixels(band.key.band) * decoder.extraBytesPerPixel + page.image.wholeImageBytes
            val total = bytes + working
            val reservation = if (band.visible) {
                admitVisible(band.key, total, working) ?: return
            } else {
                resources.tileBytes.tryReserve(total) ?: return
            }
            // Kept outside the decoding call, whose result cancellation would otherwise discard.
            var decoded: DecodedTile? = null
            try {
                // A decode cannot be interrupted, so cancellation waits for it to finish.
                withContext(resources.decoding + NonCancellable) {
                    decoded = decoder.decode(bands.top(band.key.band), bands.bottom(band.key.band), bands.sample)
                }
            } finally {
                val result = decoded
                if (result == null) {
                    reservation.release()
                } else {
                    val shownBand = ShownBand(band.key, bands, result, reservation.keep(bytes))
                    val stored = synchronized(lock) {
                        val current = wanted.value.needs.firstOrNull { it.key == band.key }
                        val roomToKeep = current?.visible == true || (visibleWaiting == 0 && !resources.tileBytes.isContended)
                        val keep = !closed && this.bands?.sample == bands.sample && current != null && roomToKeep
                        if (keep) shown.put(band.key, shownBand)?.dispose()
                        keep
                    }
                    if (stored) refresh() else shownBand.dispose()
                }
            }
        }

        /**
         * Reserves [total] bytes for the visible band [key], whose decoding works with [working] of
         * them, once the bands the view needs and that decoding fit the pixel budget together.
         *
         * While it waits, every change to the bands the view needs drops hidden bands again and
         * checks again whether it fits. A band that no longer fits fails the page with
         * [BudgetExceededException], and one no longer wanted on show returns null without waiting
         * further, since the page then decodes what it wants instead.
         */
        private suspend fun admitVisible(key: BandKey, total: Long, working: Long): ResourceBudget.Reservation? {
            var seen = visibleBands.value
            // Kept outside the waiting, whose result cancellation would otherwise discard.
            var granted: ResourceBudget.Reservation? = null
            var unwanted = false
            synchronized(lock) { visibleWaiting++ }
            try {
                if (!wantedWithRoomBesideTheView(key, working)) return null
                resources.tileBytes.tryReserve(total)?.let { return it }
                coroutineScope {
                    val waiting = launch { granted = resources.tileBytes.reserve(total) }
                    val watching = launch {
                        while (true) {
                            seen = visibleBands.first { it !== seen }
                            if (!wantedWithRoomBesideTheView(key, working)) {
                                unwanted = true
                                waiting.cancel()
                                break
                            }
                        }
                    }
                    waiting.join()
                    watching.cancel()
                }
            } catch (failure: Throwable) {
                granted?.release()
                throw failure
            } finally {
                synchronized(lock) { visibleWaiting-- }
            }
            if (unwanted) {
                granted?.release()
                return null
            }
            return granted
        }

        /**
         * Takes hidden bands off every page and shows the result before releasing them, then says
         * whether the visible band [key] is still wanted on show.
         *
         * @throws BudgetExceededException when it is wanted, but the bands the view needs and
         *   [working] bytes for decoding it do not fit the pixel budget together.
         */
        private fun wantedWithRoomBesideTheView(key: BandKey, working: Long): Boolean {
            val (hidden, needed) = synchronized(lock) {
                val hidden = this@ReaderSession.pages.values.flatMap { it.detachHidden() }
                val wantedNow = !closed && this@ReaderSession.pages[index] === this && key in visibleKeys()
                hidden to if (wantedNow) visibleBandBytes() + working else null
            }
            if (hidden.isNotEmpty()) showThenDispose(hidden)
            val capacity = resources.tileBytes.capacity
            if (needed != null && needed > capacity) throw BudgetExceededException(needed, capacity)
            return needed != null
        }
    }

    /** Shows the view without [detached] bands, which no page holds any more, before releasing them, so the view never shows released pixels. */
    private fun showThenDispose(detached: List<ShownBand>) {
        try {
            refresh()
        } finally {
            detached.forEach { it.dispose() }
        }
    }

    private fun PageReference.cannotBeShown(): String? = when {
        failure != null -> "This page couldn't be read when it was added."
        contentSha256 == null -> "This page was added before Renkan could check it. Rescan your library to show it."
        else -> null
    }

    private fun describeOpening(failure: Exception): String = when (failure) {
        is ChapterUnavailableException, is IOException -> "Renkan can't open this chapter's file. Rescan your library or relink the chapter."
        else -> "This chapter can't be opened."
    }

    private fun describePage(failure: Exception): String = when (failure) {
        is ChapterChangedException -> "This page changed since it was added. Rescan your library to update it."
        is PageReadException -> "This page can't be read."
        is BudgetExceededException -> "This page is too large to show on this device."
        is PageStorageException -> "There isn't enough storage to show this page."
        is IOException -> "Renkan couldn't read this page."
        else -> "This page can't be shown."
    }

    private companion object {
        const val CHANGED = "This chapter changed in your library, so your place isn't saved. Go back and open it again."
        const val NOT_SAVED = "Your place couldn't be saved."
    }
}
