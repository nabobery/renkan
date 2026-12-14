package app.renkan.reader

import app.renkan.library.storage.ReadingDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PagedLayoutTest {

    private val portrait = 1.5
    private val wide = 0.5

    @Test
    fun singlePagesShowOneAtATimeFittedWholeAndCentred() {
        val layout = PagedLayout(1000, 800, listOf(portrait, wide, null), twoPages = false, direction = ReadingDirection.RightToLeft)

        assertEquals(listOf(0..0, 1..1, 2..2), layout.screens)
        assertEquals(listOf(PagePlacement(0, 233, 0, 534, 800)), layout.placements(0))
        assertEquals(listOf(PagePlacement(1, 0, 150, 1000, 500)), layout.placements(1))
        assertEquals(listOf(PagePlacement(2, 233, 0, 534, 800)), layout.placements(2), "An unknown size is taken as a typical page.")
    }

    @Test
    fun spreadsKeepTheCoverAndWidePagesAloneAndPairAgainAfterThem() {
        val aspects = listOf(portrait, portrait, portrait, wide, portrait, portrait, portrait, portrait, wide)
        val layout = PagedLayout(1200, 900, aspects, twoPages = true, direction = ReadingDirection.RightToLeft)

        assertEquals(listOf(0..0, 1..2, 3..3, 4..5, 6..7, 8..8), layout.screens)
        assertEquals(listOf(0, 1, 1, 2, 3, 3, 4, 4, 5), aspects.indices.map { layout.screenOf(it) })
        assertEquals(5, layout.lastScreen)
    }

    @Test
    fun aPageLeftWithoutAPartnerStaysAlone() {
        val layout = PagedLayout(1200, 900, List(4) { portrait }, twoPages = true, direction = ReadingDirection.LeftToRight)

        assertEquals(listOf(0..0, 1..2, 3..3), layout.screens)
        assertEquals(listOf(0..0), PagedLayout(1, 1, listOf(portrait), twoPages = true, direction = ReadingDirection.LeftToRight).screens)
    }

    @Test
    fun rightToLeftPutsTheEarlierPageOnTheRightAndLeftToRightOnTheLeft() {
        val aspects = List(3) { portrait }

        val rightToLeft = PagedLayout(1200, 900, aspects, twoPages = true, direction = ReadingDirection.RightToLeft).placements(1)
        val leftToRight = PagedLayout(1200, 900, aspects, twoPages = true, direction = ReadingDirection.LeftToRight).placements(1)

        assertEquals(listOf(PagePlacement(1, 600, 0, 600, 900), PagePlacement(2, 0, 0, 600, 900)), rightToLeft)
        assertEquals(listOf(PagePlacement(1, 0, 0, 600, 900), PagePlacement(2, 600, 0, 600, 900)), leftToRight)
    }

    @Test
    fun topToBottomStacksTheEarlierPageAboveTheLaterOne() {
        val layout = PagedLayout(800, 1200, List(3) { portrait }, twoPages = true, direction = ReadingDirection.TopToBottom)

        assertEquals(listOf(PagePlacement(1, 200, 0, 400, 600), PagePlacement(2, 200, 600, 400, 600)), layout.placements(1))
        assertEquals(listOf(PagePlacement(0, 0, 0, 800, 1200)), layout.placements(0))
    }

    @Test
    fun pagesOfASpreadShareOneWholePixelEdgeEvenWhenItFallsBetweenPixels() {
        val aspects = listOf(portrait, 1.37, 1.61)
        for (direction in listOf(ReadingDirection.RightToLeft, ReadingDirection.LeftToRight, ReadingDirection.TopToBottom)) {
            for (size in listOf(1001 to 701, 999 to 1333, 1280 to 721)) {
                val layout = PagedLayout(size.first, size.second, aspects, twoPages = true, direction = direction)
                val (first, second) = layout.placements(1).sortedBy { if (direction == ReadingDirection.TopToBottom) it.top else it.left }
                if (direction == ReadingDirection.TopToBottom) {
                    assertEquals(first.top + first.height, second.top, "$direction at $size")
                    assertEquals(first.left to first.width, second.left to second.width, "$direction at $size")
                } else {
                    assertEquals(first.left + first.width, second.left, "$direction at $size")
                    assertEquals(first.top to first.height, second.top to second.height, "$direction at $size")
                }
                assertEquals(true, layout.placements(1).all { it.left >= 0 && it.top >= 0 && it.left + it.width <= size.first && it.top + it.height <= size.second }, "$direction at $size stays inside the view")
            }
        }
    }

    @Test
    fun aStripBesideASquareGetsAWholePixelOfItsOwnInsideTheView() {
        val pair = PagedLayout(900, 900, listOf(portrait, 1.0, 3000.0), twoPages = true, direction = ReadingDirection.LeftToRight).placements(1)

        assertEquals(2, pair.size)
        assertTrue(pair.all { it.width > 0 && it.left >= 0 && it.left + it.width <= 900 }, "$pair")
        assertTrue(pair.first().let { it.left + it.width } <= pair.last().left, "$pair")
    }

    @Test
    fun everyPageOfAScreenIsAtLeastAPixelInsideTheViewApartFromTheOthersAndInReadingOrder() {
        val shapes = listOf(listOf(portrait, 1.0, 3000.0), listOf(portrait, 3000.0, 1.0), listOf(portrait, 0.999, 1 / 3000.0), listOf(portrait, 3000.0, 3000.0), listOf(portrait, portrait, 1.37))
        val sizes = listOf(1 to 1, 1 to 2, 2 to 1, 2 to 2, 3 to 900, 900 to 3, 900 to 900, 1001 to 701, 4000 to 1)
        for (aspects in shapes) for ((width, height) in sizes) for (twoPages in listOf(false, true)) {
            for (direction in listOf(ReadingDirection.RightToLeft, ReadingDirection.LeftToRight, ReadingDirection.TopToBottom)) {
                val layout = PagedLayout(width, height, aspects, twoPages, direction)
                for (screen in 0..layout.lastScreen) {
                    val placed = layout.placements(screen)
                    val case = "$aspects at $width × $height, ${if (twoPages) "two pages" else "single"}, $direction, screen $screen: $placed"
                    assertEquals(layout.screens[screen].toList(), placed.map { it.page }, case)
                    assertTrue(placed.all { it.width >= 1 && it.height >= 1 && it.left >= 0 && it.top >= 0 && it.left + it.width <= width && it.top + it.height <= height }, case)
                    val along = placed.map { if (direction == ReadingDirection.TopToBottom) it.top until it.top + it.height else it.left until it.left + it.width }
                    val inOrder = if (direction == ReadingDirection.RightToLeft) along.reversed() else along
                    assertTrue(inOrder.zipWithNext().all { (earlier, later) -> earlier.last < later.first }, "Pages overlap or leave reading order. $case")
                }
            }
        }
    }

    @Test
    fun aViewTooSmallToGiveTwoPagesAPixelEachShowsThemOneAtATime() {
        val aspects = List(3) { portrait }

        assertEquals(listOf(0..0, 1..1, 2..2), PagedLayout(1, 900, aspects, twoPages = true, direction = ReadingDirection.RightToLeft).screens)
        assertEquals(listOf(0..0, 1..1, 2..2), PagedLayout(900, 1, aspects, twoPages = true, direction = ReadingDirection.TopToBottom).screens)
        assertEquals(listOf(0..0, 1..2), PagedLayout(2, 900, aspects, twoPages = true, direction = ReadingDirection.LeftToRight).screens)
    }
}
