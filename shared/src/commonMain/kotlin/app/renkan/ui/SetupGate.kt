package app.renkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import app.renkan.library.SetupController
import app.renkan.library.SetupState

@Composable
internal fun SetupGate(
    setup: SetupController?,
    shared: String?,
    readerOpen: Boolean,
    restoring: Boolean,
    picking: Boolean,
    backHandler: @Composable (enabled: Boolean, onBack: () -> Unit) -> Unit,
    awayFromLibrary: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (setup == null) {
        content()
        return
    }
    if (shared != null || readerOpen || restoring || picking || awayFromLibrary) {
        SideEffect { setup.defer() }
    } else {
        when (key(setup) { setup.state.collectAsState().value }) {
            SetupState.Loading -> {
                LaunchedEffect(setup) { setup.load() }
                Surface(Modifier.fillMaxSize()) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("Loading…", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
                return
            }
            SetupState.Welcome -> {
                backHandler(true, setup::dismiss)
                OnboardingScreen(onDismiss = setup::dismiss)
                return
            }
            SetupState.Bypassed -> Unit
        }
    }
    content()
}
