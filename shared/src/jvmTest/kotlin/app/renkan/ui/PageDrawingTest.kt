package app.renkan.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import app.renkan.reader.PageTile
import app.renkan.reader.VisiblePage
import app.renkan.reader.snapEdge
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ImageInfo

/** Bands of a page drawn next to each other look like the page drawn whole. Drawing needs Compose's graphics, which a UI test sets up. */
@OptIn(ExperimentalTestApi::class)
class PageDrawingTest {

    private val translucent = 0x80ffccbc.toInt()
    private val viewWidth = 721
    private val viewHeight = 1300

    /** An image [width] × [height] of one [color], translucent unless given otherwise. */
    private fun flat(width: Int, height: Int, color: Int = translucent): ImageBitmap {
        val bitmap = Bitmap()
        bitmap.allocPixels(ImageInfo.makeN32(width, height, ColorAlphaType.UNPREMUL))
        bitmap.erase(color)
        return bitmap.asComposeImageBitmap()
    }

    /** The view's pixels once [pages] are drawn over an opaque background. */
    private fun draw(pages: List<VisiblePage>): IntArray {
        val target = Bitmap().apply { allocN32Pixels(viewWidth, viewHeight) }
        val canvas = org.jetbrains.skia.Canvas(target)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas.asComposeCanvas(), Size(viewWidth.toFloat(), viewHeight.toFloat())) {
            drawRect(Color.White)
            drawPages(pages)
        }
        canvas.close()
        return IntArray(viewWidth * viewHeight).also { target.asComposeImageBitmap().readPixels(it) }
    }

    private fun IntArray.row(y: Int, x: Int = viewWidth / 2) = this[y * viewWidth + x]

    /** Page bands cut at [rows] of an 800 × 1200 page shown [viewWidth] wide from [top]. */
    private fun page(top: Float, vararg rows: Int): VisiblePage {
        val height = 1200.0 * viewWidth / 800
        val scale = height / 1200
        fun edge(row: Int) = (if (row == 1200) height else row * scale).toFloat()
        val cuts = listOf(0) + rows.toList() + 1200
        val tiles = cuts.zipWithNext { from, to -> PageTile(flat(800, to - from), edge(from), edge(to)) }
        return VisiblePage(number = 1, top = top, height = height.toFloat(), tiles = tiles, failure = null)
    }

    @Test
    fun translucentBandsMeetingBetweenPixelsBlendTheirSharedRowOnceLikeTheWholePage() = runComposeUiTest {
        for (top in listOf(0f, 13.25f, -0.6f, 37.5f)) {
            val whole = draw(listOf(page(top)))
            val split = draw(listOf(page(top, 655)))
            val boundary = top + 655 * viewWidth / 800f

            for (y in 0 until viewHeight) {
                assertEquals(whole.row(y).toUInt().toString(16), split.row(y).toUInt().toString(16), "Row $y with the page at $top and bands meeting at $boundary")
            }
            val inside = whole.row(600)
            assertEquals(inside, split.row(boundary.toInt()), "The flat page shows no line where its bands meet, at $boundary")
        }
    }

    @Test
    fun aFinalBandThinnerThanAPixelLeavesThePageLookingWhole() = runComposeUiTest {
        val whole = draw(listOf(page(5.25f)))
        val split = draw(listOf(page(5.25f, 655, 1199)))

        for (y in 0 until viewHeight) assertEquals(whole.row(y), split.row(y), "Row $y")
    }

    @Test
    fun aPagePlacedBesideAnotherIsDrawnOnlyInItsOwnColumns() = runComposeUiTest {
        val white = 0xffffffff.toInt()
        val placed = page(0f, 655).copy(left = 100f, width = 300f)
        val shown = draw(listOf(placed))

        assertEquals(listOf(white, shown.row(300, 100), shown.row(300, 399), white), listOf(shown.row(300, 99), shown.row(300, 100), shown.row(300, 399), shown.row(300, 400)))
        assertEquals(true, shown.row(300, 100) != white)
        assertEquals(shown.row(300, 250), shown.row(590, 250), "The bands meet without a line beside other pages too.")
    }

    @Test
    fun aFinalBandOfAnotherColourIsDrawnOnThePagesLastRowOnceAtAnyScaleAndOffset() = runComposeUiTest {
        val red = 0x80e60018.toInt()
        val white = 0xffffffff.toInt()
        // A 1,025-row page whose last row is red, shown at a whole, a half and a third of its size.
        for (shownHeight in listOf(1025f, 512.5f, 1025f / 3)) {
            for (top in listOf(0f, 0.25f, 0.5f, 0.75f, -0.4f, 7.5f)) {
                val scale = shownHeight / 1025
                fun page(vararg tiles: PageTile) = VisiblePage(number = 1, top = top, height = shownHeight, tiles = tiles.toList(), failure = null, width = 400f)
                val split = draw(listOf(page(PageTile(flat(800, 1024), 0f, 1024 * scale), PageTile(flat(800, 1, red), 1024 * scale, shownHeight))))
                val wholeCream = draw(listOf(page(PageTile(flat(800, 1025), 0f, shownHeight))))
                val wholeRed = draw(listOf(page(PageTile(flat(800, 1025, red), 0f, shownHeight))))
                val last = snapEdge(top + shownHeight) - 1
                val case = "at $shownHeight pixels from $top"

                assertEquals(wholeRed.row(last, 200).toUInt().toString(16), split.row(last, 200).toUInt().toString(16), "The last row $last is not the last band's colour $case")
                for (y in maxOf(0, snapEdge(top)) until last) assertEquals(wholeCream.row(y, 200), split.row(y, 200), "Row $y $case")
                for (y in last + 1 until last + 4) assertEquals(white, split.row(y, 200), "Row $y below the page $case")
            }
        }
    }

    @Test
    fun pageOneRowHighBelowAnotherIsDrawnOnItsOwnRowAtAnyOffset() = runComposeUiTest {
        val red = 0xffe60018.toInt()
        val cream = 0xffffeedd.toInt()
        val white = 0xffffffff.toInt()
        for (top in listOf(1_299f, 600f, 600.25f, 600.5f, 600.75f, 599.4f)) {
            val above = VisiblePage(number = 1, top = top - 900f, height = 900f, tiles = listOf(PageTile(flat(800, 1200, cream), 0f, 900f)), failure = null)
            val thin = VisiblePage(number = 2, top = top, height = 1f, tiles = listOf(PageTile(flat(30_000, 10, red), 0f, 1f)), failure = null)
            val shown = draw(listOf(above, thin))
            val row = snapEdge(top)

            assertEquals(listOf(cream, red), listOf(shown.row(row - 1), shown.row(row)), "Rows ${row - 1} and $row with the thin page at $top")
            if (row + 1 < viewHeight) assertEquals(white, shown.row(row + 1), "Row ${row + 1} below the thin page at $top")
        }
    }
}
