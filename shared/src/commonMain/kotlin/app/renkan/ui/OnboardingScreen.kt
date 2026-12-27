package app.renkan.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.renkan.library.NotificationAction
import app.renkan.library.NotificationAttempt
import app.renkan.library.NotificationStatus
import app.renkan.library.SetupController
import app.renkan.library.notificationAction
import kotlinx.coroutines.isActive

class SetupNotifications(
    val setup: SetupController,
    internal val status: NotificationStatus,
    internal val permissionMissing: Boolean,
    internal val canRequest: () -> Boolean,
    internal val launch: () -> Unit,
    internal val onOpenNotificationSettings: () -> Unit,
)

val LocalSetupNotifications = compositionLocalOf<SetupNotifications?> { null }

@Composable
internal fun OnboardingScreen(onDismiss: () -> Unit) {
    val notifications = LocalSetupNotifications.current
    val attempt = notifications?.setup?.notificationAttempt?.collectAsState()?.value ?: NotificationAttempt.Ready
    val action = if (notifications == null) NotificationAction.None else {
        notificationAction(notifications.status, notifications.permissionMissing, attempt)
    }
    var showNotifications by rememberSaveable { mutableStateOf(false) }
    val step = notifications?.takeIf { showNotifications && it.status != NotificationStatus.NotApplicable }
    val next = step == null && action != NotificationAction.None
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.End).widthIn(min = 48.dp).heightIn(min = 48.dp),
                ) {
                    Text("Skip")
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (step == null) Image(RenkanLogo, contentDescription = null, modifier = Modifier.size(72.dp))
                    Text(
                        when (step?.status) {
                            null, NotificationStatus.NotApplicable -> "Welcome to Renkan"
                            NotificationStatus.On -> "Notifications are on"
                            NotificationStatus.Off -> if (action == NotificationAction.Allow) "Notifications" else "Notifications are off"
                            NotificationStatus.DownloadsOff -> "Download notifications are off"
                            NotificationStatus.RefreshOff -> "Library refresh notifications are off"
                        },
                        modifier = Modifier.semantics {
                            heading()
                            liveRegion = LiveRegionMode.Polite
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        textAlign = TextAlign.Center,
                    )
                    if (step != null) {
                        IntroductionText("Get updates on download progress and scheduled library refreshes.")
                        IntroductionText("Downloads and library refreshes still run without notifications.")
                    } else {
                        IntroductionText("Add a CBZ file or folder to your library and read offline.")
                    }
                }
                val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                if (step != null && action != NotificationAction.None) {
                    val screen = rememberCoroutineScope()
                    Button(
                        onClick = {
                            if (action == NotificationAction.Allow) {
                                step.setup.requestNotifications(
                                    canRequest = { screen.isActive && step.canRequest() },
                                    launch = step.launch,
                                )
                            } else {
                                step.onOpenNotificationSettings()
                            }
                        },
                        enabled = attempt != NotificationAttempt.Saving,
                        modifier = target,
                    ) {
                        Text(if (action == NotificationAction.Allow) "Allow" else "Open settings")
                    }
                    TextButton(onClick = onDismiss, modifier = target) {
                        Text("Continue without notifications", textAlign = TextAlign.Center)
                    }
                } else {
                    Button(onClick = { if (next) showNotifications = true else onDismiss() }, modifier = target) {
                        Text(if (next) "Next" else "Finish")
                    }
                }
            }
        }
    }
}

@Composable
private fun IntroductionText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}
