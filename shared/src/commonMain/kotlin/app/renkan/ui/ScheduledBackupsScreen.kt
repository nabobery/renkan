package app.renkan.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.renkan.backup.CopyFileProblem
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.ExportTarget
import app.renkan.backup.FEWEST_KEPT_COPIES
import app.renkan.backup.FoundCopy
import app.renkan.backup.MOST_KEPT_COPIES
import app.renkan.backup.RecoveryProblem
import app.renkan.backup.RecoveryState
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import app.renkan.backup.ScheduledBackups
import app.renkan.backup.UNENCRYPTED_COPY_WARNING

internal const val LATEST_COPY_TAG = "latest-copy"
internal const val RECOVERY_STATUS_TAG = "recovery-status"
private const val SUGGESTED_KEPT = 7
internal const val BACK_UP_NOW_EXPLANATION =
    "Back up now makes a copy at once, also while the schedule is paused. The schedule never deletes copies made this way."
internal const val OLD_FOLDER_COPIES =
    "Changing the folder leaves every copy in the current folder where it is. The schedule never deletes those copies, " +
        "or any file that was already in the new folder. It deletes only copies it makes in the new folder."
private const val PAUSED = "Paused. No scheduled copies are made until you resume. Resuming makes one copy if one is due."
private const val SEPARATE_SCHEDULE = "Setting up again starts a separate schedule, which never deletes the earlier schedule's copies."

/**
 * The daily schedule to a folder, its latest result, and recovery of an empty library from a folder of copies. With
 * [onExport] a file for another app can be exported from here.
 */
@Composable
internal fun ScheduledBackupsScreen(
    backups: ScheduledBackups,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onExport: (() -> Unit)? = null,
    backLabel: String = "Back to More",
) {
    val state = backups.state.collectAsState().value
    Scaffold(
        modifier = modifier,
        topBar = { RepositoryTopBar("Scheduled backups", backLabel, onBack, notice = null, onDismissNotice = {}) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Column(
            Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding).verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Explanation(
                "While Renkan is open, it saves a copy of your library to a folder once a day and checks it. A copy holds your " +
                    "titles, chapters and reading, but no chapter files. Copies are encrypted only when you choose it.",
            )
            state.recoverySecret?.let { RecoverySecretShown(it, backups::secretSaved) }
            state.problem?.let { problem ->
                Text(
                    problem.text(),
                    Modifier.repositoryContent().announceWhen(state.recovery == RecoveryState.Idle),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (!state.loaded) {
                Line("Reading the schedule…")
            } else {
                val schedule = state.schedule
                when {
                    schedule != null -> Running(state, schedule, backups)
                    state.scheduled -> Unreadable(state, backups)
                    else -> Setup(state, backups)
                }
            }
            BackupSection("Recover a library") { Recovery(state.recovery, backups) }
            onExport?.let { export ->
                BackupSection("Export for another app") {
                    Explanation("Saves a file of your library or one collection that ${ExportTarget.apps} can restore.")
                    OutlinedButton(onClick = export, modifier = Modifier.repositoryContent()) { Text("Export a backup") }
                }
            }
        }
    }
}

private fun Modifier.announceWhen(active: Boolean) = if (active) semantics { liveRegion = LiveRegionMode.Polite } else this

@Composable
private fun Running(state: ScheduleState, schedule: DailySchedule, backups: ScheduledBackups) {
    BackupSection("Daily backup") {
        Line("Folder: ${state.folder}")
        Line(if (state.paused) PAUSED else "Next copy is due ${schedule.nextDue.text}.")
        Line(schedule.kept?.let { "Keeps the newest $it copies." } ?: "The number of copies to keep can't be read, so no copy is deleted.")
        Explanation(if (schedule.notes) "Includes notes." else "Leaves out notes.")
        Explanation(if (schedule.searches) "Includes saved searches." else "Leaves out saved searches.")
        Explanation(if (schedule.encrypted) "Copies are encrypted." else "Copies aren't encrypted.")
    }
    BackupSection("Latest backup") {
        Line(schedule.lastSuccess?.let { "Last saved ${it.text}." } ?: "No copy has been saved yet.")
        Text(
            schedule.latest.text(schedule.encrypted),
            Modifier.repositoryContent().testTag(LATEST_COPY_TAG).announceWhen(state.problem == null && state.recovery == RecoveryState.Idle),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (schedule.unfinished) Line("An unfinished copy is checked before the next one.")
        if (state.backingUp) Line("Making a copy now…")
        Button(onClick = backups::backUpNow, enabled = !state.working && !state.backingUp, modifier = Modifier.repositoryContent()) {
            Text("Back up now")
        }
        Explanation(BACK_UP_NOW_EXPLANATION)
    }
    BackupSection("Schedule settings") {
        var kept by rememberSaveable(schedule.kept) { mutableStateOf((schedule.kept ?: SUGGESTED_KEPT).toString()) }
        val count = kept.toIntOrNull()?.takeIf { it in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES }
        KeptField(kept) { kept = it }
        OutlinedButton(
            onClick = { count?.let(backups::keep) },
            enabled = count != null && count != schedule.kept && !state.working,
            modifier = Modifier.repositoryContent(),
        ) { Text("Change number to keep") }
        HorizontalDivider()
        OutlinedButton(
            onClick = if (state.paused) backups::resume else backups::pause,
            enabled = !state.working,
            modifier = Modifier.repositoryContent(),
        ) { Text(if (state.paused) "Resume" else "Pause") }
        Explanation("Pausing keeps the schedule's settings and copies.")
        HorizontalDivider()
        OutlinedButton(onClick = backups::changeFolder, enabled = !state.working, modifier = Modifier.repositoryContent()) { Text("Change folder") }
        Explanation(OLD_FOLDER_COPIES)
        HorizontalDivider()
        TurnOff(state, backups)
    }
}

@Composable
private fun TurnOff(state: ScheduleState, backups: ScheduledBackups) {
    OutlinedButton(onClick = backups::turnOff, enabled = !state.working, modifier = Modifier.repositoryContent()) { Text("Turn off") }
    Explanation("Turning off keeps every copy in the folder.")
    Explanation(SEPARATE_SCHEDULE)
}

@Composable
private fun Unreadable(state: ScheduleState, backups: ScheduledBackups) {
    BackupSection("Daily backup") {
        Line("Folder: ${state.folder}")
        TurnOff(state, backups)
    }
}

@Composable
private fun Setup(state: ScheduleState, backups: ScheduledBackups) {
    var kept by rememberSaveable { mutableStateOf(SUGGESTED_KEPT.toString()) }
    var notes by rememberSaveable { mutableStateOf(false) }
    var searches by rememberSaveable { mutableStateOf(false) }
    var acknowledged by rememberSaveable { mutableStateOf(false) }
    var chosenEncryption by rememberSaveable { mutableStateOf(false) }
    val encrypted = chosenEncryption && state.encryptionAvailable
    val count = kept.toIntOrNull()?.takeIf { it in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES }
    BackupSection("Daily backup is off") {
        Line(
            "A copy holds a library of up to ${grouped(backups.rowLimit)} chapters and pages together. " +
                "A larger library is refused before anything is written.",
        )
        Line(state.folder?.let { "Folder: $it" } ?: "No folder chosen.")
        OutlinedButton(onClick = backups::chooseFolder, enabled = !state.working, modifier = Modifier.repositoryContent()) {
            Text(if (state.folder == null) "Choose a folder" else "Choose another folder")
        }
        KeptField(kept) { kept = it }
    }
    BackupSection("Copy contents") {
        Choice("Include notes", notes) { notes = it }
        Choice("Include saved searches", searches) { searches = it }
    }
    BackupSection("Encryption") {
        EncryptionChoice(state.encryptionAvailable, encrypted) { chosenEncryption = it }
        if (!encrypted) {
            Text(UNENCRYPTED_COPY_WARNING, Modifier.repositoryContent(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Choice("I understand", acknowledged) { acknowledged = it }
        }
        val ready = encrypted || acknowledged
        Button(
            onClick = { if (count != null && ready) backups.turnOn(count, notes, searches, acknowledged && !encrypted, encrypted) },
            enabled = state.folder != null && count != null && ready && !state.working,
            modifier = Modifier.repositoryContent(),
        ) { Text("Back up daily") }
    }
}

@Composable
private fun KeptField(value: String, onChange: (String) -> Unit) {
    val valid = value.toIntOrNull()?.let { it in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES } == true
    OutlinedTextField(
        value = value,
        onValueChange = { typed -> onChange(typed.filter(Char::isDigit).take(3)) },
        modifier = Modifier.repositoryContent(),
        label = { Text("Copies to keep") },
        supportingText = { Text("From $FEWEST_KEPT_COPIES to $MOST_KEPT_COPIES.") },
        isError = !valid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
internal fun Choice(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.repositoryContent().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Recovery(recovery: RecoveryState, backups: ScheduledBackups) {
    Explanation("Renkan checks every copy in the folder you choose and recovers only into an empty library. It never merges a copy into a library.")
    var typedSecret by remember(recovery is RecoveryState.Found || recovery == RecoveryState.Checking) { mutableStateOf("") }
    val busy = recovery == RecoveryState.Checking || recovery is RecoveryState.Recovering
    OutlinedButton(
        onClick = { typedSecret = ""; backups.findCopies() },
        enabled = !busy,
        modifier = Modifier.repositoryContent(),
    ) { Text("Choose a folder to recover from") }
    val status = when (recovery) {
        RecoveryState.Idle -> null
        RecoveryState.Checking -> "Checking the copies…"
        is RecoveryState.Recovering -> "Recovering the copy from ${recovery.copy.created.text}…"
        RecoveryState.Recovered -> "Recovered. The library holds the copy's titles and reading."
        is RecoveryState.Refused -> recovery.reason.text()
        is RecoveryState.Found -> recovery.schedules.firstOrNull()?.newest?.let { "The newest intact copy is ${it.described()}." }
            ?: "This folder has no intact copy."
    }
    status?.let {
        val result = remember { FocusRequester() }
        Text(
            it,
            Modifier.repositoryContent().testTag(RECOVERY_STATUS_TAG).focusRequester(result).focusable()
                .announceWhen(recovery !is RecoveryState.Found || !recovery.wrongSecret),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (recovery == RecoveryState.Checking) {
            LaunchedEffect(result) { result.requestFocus() }
        }
    }
    if (recovery is RecoveryState.Found) {
        val firstSchedule = recovery.schedules.indexOfFirst { it.newest.run != null }
        recovery.schedules.forEachIndexed { index, copies ->
            val newest = copies.newest
            val madeNow = newest.run == null
            if (index > 0) {
                HorizontalDivider()
                Line(
                    when {
                        madeNow -> "The newest intact copy made with Back up now is from ${newest.created.text}."
                        index == firstSchedule -> "A schedule's newest intact copy is ${newest.described()}."
                        else -> "Another schedule's newest intact copy is ${newest.described()}."
                    },
                )
            }
            Line(
                copies.fallback?.let { "If it can't be used, the next intact copy is ${it.described()}." }
                    ?: if (madeNow) "No other intact copy made with Back up now is there to fall back on."
                    else "No other intact copy of that schedule is there to fall back on.",
            )
            Button(onClick = { backups.recover(newest) }, modifier = Modifier.repositoryContent()) { Text("Recover the copy from ${newest.created.text}") }
            copies.fallback?.let { fallback ->
                OutlinedButton(onClick = { backups.recover(fallback) }, modifier = Modifier.repositoryContent()) {
                    Text("Recover the earlier copy from ${fallback.created.text}")
                }
            }
        }
        if (recovery.unusable.isNotEmpty()) {
            Line(unusableText(recovery.unusable))
            Line("Files that can't be used may include copies newer than the ones offered.")
        }
        UnlockCopies(recovery, typedSecret, { typedSecret = it }, backups::unlockCopies)
    }
    if (recovery != RecoveryState.Idle && !busy) TextButton(onClick = backups::dismissRecovery) { Text("Dismiss") }
}

/** When [this] copy was made, and its run, or that it was made with Back up now. */
private fun FoundCopy.described() = if (run == null) "from ${created.text}, made with Back up now" else "from ${created.text}, run $run"

/** [count] with a comma between each group of three digits. */
internal fun grouped(count: Int): String = count.toString().reversed().chunked(3).joinToString(",").reversed()

private fun unusableText(unusable: Map<CopyFileProblem, Int>): String {
    val parts = CopyFileProblem.entries.mapNotNull { problem ->
        unusable[problem]?.let { count ->
            "$count " + when (problem) {
                CopyFileProblem.Damaged -> "damaged or incomplete"
                CopyFileProblem.Unsupported -> "made by a newer version of Renkan"
                CopyFileProblem.Unreadable -> "unreadable"
                CopyFileProblem.Locked -> "encrypted"
            }
        }
    }
    val total = unusable.values.sum()
    return "${if (total == 1) "1 file" else "$total files"} in this folder can't be used: ${parts.joinToString(", ")}."
}

/** How the latest copy ended, for a schedule whose copies are [encrypted] or not. */
internal fun CopyOutcome.text(encrypted: Boolean = false) = when (this) {
    CopyOutcome.None -> "No copy has been made in this folder yet."
    CopyOutcome.Saved -> "The latest copy was saved and checked."
    CopyOutcome.CleanupIncomplete -> "Some files from an earlier attempt or older copies could not be removed yet. Renkan checks them again next time."
    CopyOutcome.Interrupted -> "The app stopped during the latest copy. Earlier copies were left alone."
    CopyOutcome.KeyUnavailable ->
        "The latest copy wasn't made because this schedule's recovery secret can't be read from the device's secret store. " +
            "No unencrypted copy was written. Unlock or allow the secret store, then choose Back up now. If the secret is " +
            "gone, turn the schedule off and set it up again. Earlier copies still open with the recovery secret shown at setup."
    CopyOutcome.CapacityUnavailable -> "The latest copy waits until other work ends and free space can be checked."
    CopyOutcome.TooLarge -> if (encrypted) {
        "The library is larger than an encrypted copy can hold on this device, which is 64 MiB of copy data. " +
            "A schedule set up again without encryption can hold up to 256 MiB."
    } else {
        "The library is larger than a copy can hold on this device."
    }
    CopyOutcome.Full -> "The latest copy failed because the folder's disk is too full."
    CopyOutcome.LostAccess -> "The latest copy failed because Renkan can no longer use the folder. Choose another one with Change folder."
    CopyOutcome.Invalid -> "The latest copy didn't read back as written, so it doesn't count."
    CopyOutcome.Failed -> "The latest copy failed."
}

private fun ScheduleProblem.text() = when (this) {
    ScheduleProblem.NeedsAcknowledgement -> "Confirm that you've read the warning first."
    ScheduleProblem.KeptOutOfRange -> "Keep from $FEWEST_KEPT_COPIES to $MOST_KEPT_COPIES copies."
    ScheduleProblem.NoFolder -> "Choose a folder first."
    ScheduleProblem.FolderUnusable -> "Renkan can't write copies to that folder. Choose another one."
    ScheduleProblem.SettingsFailed -> "The schedule's settings could not be read or saved."
    ScheduleProblem.CopyUnfinished -> "A copy is still being checked. Try again later."
    ScheduleProblem.SameFolder -> "That is already the schedule's folder."
    ScheduleProblem.ChangedElsewhere -> "Another Renkan window changed the schedule first. It is shown as it is now."
    ScheduleProblem.SecretStoreFailed -> "The device's secret store couldn't keep the recovery secret, so the schedule wasn't set up or moved."
}

internal fun RecoveryProblem.text() = when (this) {
    RecoveryProblem.LibraryNotEmpty -> "The library isn't empty. Renkan recovers only into an empty library and never merges a copy."
    RecoveryProblem.TooLarge -> "The copy is larger than this device can recover."
    RecoveryProblem.CapacityUnavailable -> "Other work is using the memory recovery needs, or the free space can't be checked. Try again later."
    RecoveryProblem.NotEnoughSpace -> "The disk that holds the library is too full, or its free space can't be checked."
    RecoveryProblem.Damaged -> "The copy changed or broke after it was checked. Choose the folder again."
    RecoveryProblem.Unsupported -> "A newer version of Renkan made the copy."
    RecoveryProblem.Locked -> "The copy is encrypted, and the recovery secret doesn't open it."
    RecoveryProblem.LostAccess -> "Renkan can't read the folder."
    RecoveryProblem.TooManyFiles -> "The folder holds more copies than Renkan checks at once. Move some elsewhere and try again."
    RecoveryProblem.Failed -> "The copy could not be recovered."
}
