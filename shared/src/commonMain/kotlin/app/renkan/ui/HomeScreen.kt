package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private data class Root(val route: HomeRoute, val label: String, val icon: ImageVector)

@Composable
internal fun HomeScreen(
    selected: HomeRoute,
    history: Boolean,
    browse: List<Pair<String, HomeRoute>>,
    more: List<Pair<String, HomeRoute>>,
    navigate: (HomeRoute) -> Unit,
    library: @Composable () -> Unit,
) {
    val roots = buildList {
        add(Root(HomeRoute.Library, "Library", Books))
        if (history) add(Root(HomeRoute.History, "History", ClockFace))
        if (browse.isNotEmpty()) add(Root(HomeRoute.Browse, "Browse", Compass))
        if (more.isNotEmpty()) add(Root(HomeRoute.More, "More", MoreActions))
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rail = roots.size > 1 && maxWidth >= 600.dp
        val bar = roots.size > 1 && !rail
        var focused by remember { mutableStateOf<HomeRoute?>(null) }
        val restore = remember(rail, bar) { focused?.takeIf { route -> roots.any { it.route == route } } }
        val requester = remember { FocusRequester() }
        if ((bar || rail) && restore != null) LaunchedEffect(rail, requester, restore) {
            requester.requestFocus()
        }
        fun rootFocus(route: HomeRoute) = (if (route == restore) Modifier.focusRequester(requester) else Modifier)
            .onFocusChanged {
                if (it.isFocused) focused = route
                else if (focused == route) focused = null
            }
        Row(Modifier.fillMaxSize()) {
            if (rail) {
                NavigationRail {
                    Column(
                        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        for (root in roots) key(root.route) {
                            NavigationRailItem(
                                modifier = rootFocus(root.route),
                                selected = root.route == selected,
                                onClick = { navigate(root.route) },
                                icon = { Icon(root.icon, contentDescription = null) },
                                label = { RootLabel(root) },
                            )
                        }
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                val insets = when {
                    bar -> WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)
                    rail -> WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
                    else -> WindowInsets(0)
                }
                Box(Modifier.weight(1f).consumeWindowInsets(insets)) {
                    when (selected) {
                        HomeRoute.Browse -> MoreScreen("Browse", browse, navigate)
                        HomeRoute.More -> MoreScreen("More", more, navigate)
                        else -> library()
                    }
                }
                if (bar) NavigationBar {
                    for (root in roots) key(root.route) {
                        NavigationBarItem(
                            modifier = rootFocus(root.route),
                            selected = root.route == selected,
                            onClick = { navigate(root.route) },
                            icon = { Icon(root.icon, contentDescription = null) },
                            label = { RootLabel(root) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RootLabel(root: Root) {
    Text(root.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private fun homeIcon(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(addPathNodes(path), fill = SolidColor(Color.Black))
    .build()

private val Books = homeIcon("Books", "M3 4h4v16H3zM9 4h3v16H9zM14 5l3-1 5 15-3 1z")
private val ClockFace = homeIcon(
    "Clock",
    "M12 2a10 10 0 1 1 0 20a10 10 0 1 1 0-20zM12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16zM11 6h2v5.5l4 3-1.2 1.6-4.8-3.6z",
)
private val Compass = homeIcon(
    "Compass",
    "M12 2a10 10 0 1 1 0 20a10 10 0 1 1 0-20zM12 4a8 8 0 1 0 0 16a8 8 0 1 0 0-16zM17 7l-3 7-7 3 3-7z",
)
