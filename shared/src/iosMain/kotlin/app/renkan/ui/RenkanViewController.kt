package app.renkan.ui

import androidx.compose.ui.window.ComposeUIViewController
import platform.UIKit.UIViewController

/** Hosts [RenkanApp] in a UIKit view controller for the iOS launcher. */
fun RenkanViewController(): UIViewController = ComposeUIViewController { RenkanApp() }
