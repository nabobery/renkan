package app.renkan.ui

import app.renkan.reader.ChapterReader
import app.renkan.reader.ReaderView
import kotlinx.coroutines.flow.MutableStateFlow

/** A reader that records what the screen tells it. */
class FakeReader(override val title: String, view: ReaderView = ReaderView.Opening) : ChapterReader {
    override val view = MutableStateFlow(view)
    val viewports = mutableListOf<Pair<Int, Int>>()
    val scrolls = mutableListOf<Float>()
    var settles = 0
        private set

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
}
