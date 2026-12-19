package app.renkan.ui

import app.renkan.library.storage.ChapterId
import app.renkan.library.storage.ReadingDirection
import app.renkan.library.storage.ReadingMode
import app.renkan.reader.ChapterReader
import app.renkan.reader.PageTurn
import app.renkan.reader.ReaderView
import kotlinx.coroutines.flow.MutableStateFlow

/** A reader that records what the screen tells it. */
class FakeReader(
    override val title: String,
    view: ReaderView = ReaderView.Opening,
    override val chapterId: ChapterId = ChapterId("c1"),
) : ChapterReader {
    override val view = MutableStateFlow(view)
    val viewports = mutableListOf<Pair<Int, Int>>()
    val scrolls = mutableListOf<Float>()
    val frames = mutableListOf<Long>()
    var settles = 0
        private set
    var retries = 0
        private set
    var readMarks = 0
        private set
    var declinedReadMarks = 0
        private set
    var claimedGoes = 0
        private set
    var declinedClaimedPlaces = 0
        private set
    val layouts = mutableListOf<Pair<ReadingMode, ReadingDirection>>()
    val turns = mutableListOf<Boolean>()

    /** What each turn answers, in turn; [PageTurn.Moved] once they run out. */
    val turnResults = ArrayDeque<PageTurn>()

    override fun setViewport(width: Int, height: Int) {
        viewports += width to height
    }

    override fun scrollBy(delta: Float): Float {
        scrolls += delta
        return delta
    }

    override fun settle() {
        settles++
    }

    override fun setLayout(mode: ReadingMode, direction: ReadingDirection) {
        layouts += mode to direction
    }

    override fun turn(forward: Boolean): PageTurn {
        turns += forward
        return turnResults.removeFirstOrNull() ?: PageTurn.Moved
    }

    override fun drawn(frame: Long) {
        frames += frame
    }

    override fun retry() {
        retries++
    }

    override fun markRead() {
        readMarks++
    }

    override fun declineReadMark() {
        declinedReadMarks++
    }

    override fun goToClaimedPlace() {
        claimedGoes++
    }

    override fun declineClaimedPlace() {
        declinedClaimedPlaces++
    }
}
