package app.renkan.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.renkan.ui.RenkanApp
import app.renkan.ui.RenkanLogo
import java.awt.Dimension

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        state = rememberWindowState(size = DpSize(960.dp, 720.dp)),
        title = "Renkan",
        icon = rememberVectorPainter(RenkanLogo),
    ) {
        LaunchedEffect(window) { window.minimumSize = Dimension(360, 480) }
        RenkanApp()
    }
}
