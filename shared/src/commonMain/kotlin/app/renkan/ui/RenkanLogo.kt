package app.renkan.ui

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** The Renkan mark: two linked pages of an open book with a vermilion bookmark. */
val RenkanLogo: ImageVector by lazy {
    ImageVector.Builder(
        name = "RenkanLogo",
        defaultWidth = 160.dp,
        defaultHeight = 160.dp,
        viewportWidth = 160f,
        viewportHeight = 160f,
    ).addPath(
        pathData = addPathNodes("M37 0H123A37 37 0 0 1 160 37V123A37 37 0 0 1 123 160H37A37 37 0 0 1 0 123V37A37 37 0 0 1 37 0Z"),
        fill = SolidColor(RenkanBrand.Ink),
    ).addPath(
        pathData = addPathNodes(
            "M23 40Q23 36 27 36C47 36 60 40 80 50C100 40 113 36 133 36Q137 36 137 40V111Q137 115 133 115" +
                "C114 115 99 119 80 130C61 119 46 115 27 115Q23 115 23 111Z",
        ),
        fill = SolidColor(RenkanBrand.Paper),
    ).addPath(
        pathData = addPathNodes("M101 41Q110 38 120 36.7V58L110.5 52 101 59Z"),
        fill = SolidColor(RenkanBrand.Vermilion),
    ).addPath(
        pathData = addPathNodes("M71 76C64 71 59 69 53 69A15 15 0 0 0 53 99C69 99 91 69 107 69A15 15 0 0 1 107 99C101 99 96 97 89 92"),
        stroke = SolidColor(RenkanBrand.Ink),
        strokeLineWidth = 10f,
        strokeLineCap = StrokeCap.Round,
    ).build()
}
