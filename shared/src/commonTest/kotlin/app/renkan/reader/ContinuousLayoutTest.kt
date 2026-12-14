package app.renkan.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContinuousLayoutTest {

    /** A 1,200 × 30,000 strip between two 800 × 1,200 pages, in a 600 × 800 view. */
    private val layout = ContinuousLayout(600, 800, listOf(1.5, 25.0, 1.5))

    @Test
    fun pagesAreScaledToTheViewWidthAndStacked() {
        assertEquals(listOf(0.0, 900.0, 15_900.0), (0..2).map(layout::top))
        assertEquals(listOf(900.0, 15_000.0, 900.0), (0..2).map(layout::height))
        assertEquals(16_800.0, layout.contentHeight)
        assertEquals(16_000.0, layout.maxScroll)
    }

    @Test
    fun anchorAndScrollConvertBothWays() {
        val middleOfStrip = LayoutAnchor(1, 0.5)

        assertEquals(8_400.0, layout.scrollFor(middleOfStrip))
        assertEquals(middleOfStrip, layout.anchorAt(8_400.0))
        assertEquals(LayoutAnchor(1, 0.0), layout.anchorAt(900.0))
        assertEquals(LayoutAnchor(0, 0.0), layout.anchorAt(-5.0))
    }

    @Test
    fun anchorKeepsItsPageWhenTheViewIsResized() {
        val anchor = layout.anchorAt(8_400.0)
        val wide = ContinuousLayout(1_000, 600, listOf(1.5, 25.0, 1.5))

        val scroll = wide.scrollFor(anchor)

        assertEquals(1_500.0 + 12_500.0, scroll)
        assertEquals(anchor, wide.anchorAt(scroll))
    }

    @Test
    fun anchorNearTheEndIsClampedWithoutChangingIt() {
        val lastPage = LayoutAnchor(2, 0.75)

        assertEquals(layout.maxScroll, layout.scrollFor(lastPage))
        assertEquals(LayoutAnchor(2, 0.75), lastPage)
        assertTrue(layout.anchorAt(layout.maxScroll).page == 2)
    }

    @Test
    fun pagesOverlappingARangeIncludeOnlyThoseItTouches() {
        assertEquals(0..1, layout.pagesBetween(0.0, 1_000.0))
        assertEquals(0..0, layout.pagesBetween(0.0, 900.0))
        assertEquals(1..1, layout.pagesBetween(900.0, 1_700.0))
        assertEquals(1..2, layout.pagesBetween(15_000.0, 20_000.0))
        assertTrue(layout.pagesBetween(16_800.0, 17_000.0).isEmpty())
    }

    @Test
    fun pageOfUnknownSizeTakesATypicalShape() {
        val unknown = ContinuousLayout(600, 800, listOf(null, 25.0))

        assertEquals(900.0, unknown.height(0))
    }
}
