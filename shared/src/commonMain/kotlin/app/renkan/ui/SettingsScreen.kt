// Based on SettingsDownloadScreen.kt and SettingsLibraryScreen.kt from Mihon (https://github.com/mihonapp/mihon,
// commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e), licensed under the Apache License, Version 2.0.
// Renkan combines both groups, separates the schedule switch from its interval and offers hidden categories by opt-in.

package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.NotificationStatus
import app.renkan.library.SettingsController
import app.renkan.library.SettingsEdit
import app.renkan.library.SettingsNotice
import app.renkan.library.SettingsState
import app.renkan.library.storage.DeviceSetting
import app.renkan.library.storage.RefreshInterval

@Composable
internal fun SettingsScreen(
    settings: SettingsController,
    onBack: () -> Unit,
    notificationStatus: NotificationStatus = NotificationStatus.NotApplicable,
    onOpenNotificationSettings: () -> Unit = {},
) {
    LaunchedEffect(settings) { settings.load() }
    val current by settings.state.collectAsState()
    val failure = (current as? SettingsState.Ready)?.notices?.minOrNull()
    val notice = when (failure) {
        SettingsNotice.Downloads -> "Settings saved, but Renkan couldn't update the download queue."
        SettingsNotice.Refresh -> "Settings saved, but Renkan couldn't update the refresh schedule."
        null -> null
    }
    Scaffold(
        topBar = {
            RepositoryTopBar("Settings", "Back", onBack, notice) {
                if (failure != null) settings.dismissNotice(failure)
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (val state = current) {
                SettingsState.Loading -> Line("Reading settings…")
                SettingsState.Unavailable -> {
                    Explanation("Renkan couldn't read or save your settings. Reload to see the current choices.")
                    TextButton(onClick = settings::load) { Text("Retry") }
                }
                is SettingsState.Ready -> {
                    Heading("Downloads")
                    if (!settings.pauseOnly) {
                        SettingSwitch("Download on unmetered networks only", state.downloadUnmeteredOnly, state.enabled(DeviceSetting.UnmeteredOnly)) {
                            settings.set(DeviceSetting.UnmeteredOnly, it)
                        }
                    }
                    SettingSwitch("Pause downloads", state.paused, state.enabled(DeviceSetting.DownloadsPaused)) {
                        settings.set(DeviceSetting.DownloadsPaused, it)
                    }
                    if (!settings.pauseOnly) RefreshSettings(state, settings, notificationStatus, onOpenNotificationSettings)
                }
            }
        }
    }
}

private fun SettingsState.Ready.enabled(setting: DeviceSetting<*>) = SettingsEdit.Device(setting) !in saving

@Composable
private fun SettingSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.repositoryContent().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun RefreshSettings(
    state: SettingsState.Ready,
    settings: SettingsController,
    notificationStatus: NotificationStatus,
    onOpenNotificationSettings: () -> Unit,
) {
    Heading("Library refresh")
    if (notificationStatus.refreshOff) RefreshNotificationsOffRow(onOpenNotificationSettings)
    val scheduled = state.interval != RefreshInterval.Off
    val scheduleEnabled = state.enabled(DeviceSetting.RefreshSchedule)
    SettingSwitch("Scheduled refresh", scheduled, scheduleEnabled) { enabled ->
        settings.set(DeviceSetting.RefreshSchedule, if (enabled) RefreshInterval.whenTurnedOn else RefreshInterval.Off)
    }
    if (scheduled) {
        IntervalChoice(state.interval, scheduleEnabled) { settings.set(DeviceSetting.RefreshSchedule, it) }
    }
    SettingSwitch("Only on unmetered networks", state.refreshUnmeteredOnly, state.enabled(DeviceSetting.RefreshUnmeteredOnly)) {
        settings.set(DeviceSetting.RefreshUnmeteredOnly, it)
    }
    SettingSwitch("Only when the battery isn't low", state.batteryNotLow, state.enabled(DeviceSetting.RefreshBatteryNotLow)) {
        settings.set(DeviceSetting.RefreshBatteryNotLow, it)
    }
    if (state.hidden.isNotEmpty()) {
        var choosing by rememberSaveable { mutableStateOf(false) }
        PreferenceRow("Hidden categories", "${state.hidden.count { it.id in state.included }} included") { choosing = true }
        if (choosing) {
            AlertDialog(
                onDismissRequest = { choosing = false },
                title = { Text("Hidden categories") },
                text = {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = "explanation") {
                            Explanation("To refresh a title in several hidden categories, include all of them.")
                        }
                        items(state.hidden, key = { it.id.value }) { category ->
                            Choice(
                                category.name,
                                category.id in state.included,
                                enabled = SettingsEdit.Category(category.id) !in state.saving,
                            ) { settings.include(category.id, it) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { choosing = false }) { Text("Done") } },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RefreshNotificationsOffRow(onOpenSettings: () -> Unit) {
    FlowRow(
        Modifier.repositoryContent().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).heightIn(min = 48.dp).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.Center) {
            Text("Refresh notifications are off", style = MaterialTheme.typography.titleSmall)
            Text(
                "Scheduled refresh updates won't show outside the app.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onOpenSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Open settings") }
    }
}

@Composable
private fun PreferenceRow(label: String, value: String, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier.repositoryContent().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(label)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun IntervalChoice(interval: RefreshInterval, enabled: Boolean, onChange: (RefreshInterval) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.repositoryContent()) {
        PreferenceRow("Refresh interval", interval.label(), enabled) { expanded = true }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            for (choice in RefreshInterval.entries) {
                if (choice == RefreshInterval.Off) continue
                DropdownMenuItem(
                    text = { Text(choice.label()) },
                    onClick = {
                        expanded = false
                        onChange(choice)
                    },
                )
            }
        }
    }
}

private fun RefreshInterval.label() = when (this) {
    RefreshInterval.Off -> "Off"
    RefreshInterval.TwelveHours -> "Every 12 hours"
    RefreshInterval.Daily -> "Daily"
    RefreshInterval.TwoDays -> "Every 2 days"
    RefreshInterval.ThreeDays -> "Every 3 days"
    RefreshInterval.Weekly -> "Weekly"
}
