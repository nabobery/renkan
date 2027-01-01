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
import androidx.compose.material3.AlertDialog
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
import app.renkan.backup.CopyLimit
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.ExportTarget
import app.renkan.backup.FEWEST_KEPT_COPIES
import app.renkan.backup.FoundCopy
import app.renkan.backup.MOST_KEPT_COPIES
import app.renkan.backup.ManualCleanup
import app.renkan.backup.RecoveryProblem
import app.renkan.backup.RecoveryState
import app.renkan.backup.ScheduleControl
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import app.renkan.backup.ScheduledBackups
import app.renkan.backup.UNENCRYPTED_COPY_WARNING
import app.renkan.backup.UnfinishedCopy

internal const val LATEST_COPY_TAG = "latest-copy"
internal const val RECOVERY_STATUS_TAG = "recovery-status"
internal const val FORGET_UNFINISHED_FIX_TAG = "forget-unfinished-fix"
private const val SUGGESTED_KEPT = 7
private const val NEVER_DELETES = "Renkan never deletes copies in this folder. Remove older ones by hand."
private const val KEPT_OLDER_COPIES = "Older copies stay in this folder."
internal const val BACK_UP_NOW_EXPLANATION =
    "Back up now makes a copy at once, also while the schedule is paused. The schedule never deletes copies made this way."
internal const val OLD_FOLDER_COPIES =
    "Changing the folder leaves every copy in the current folder where it is. The schedule never deletes those copies, " +
        "or any file that was already in the new folder. It deletes only copies it makes in the new folder."
private const val UNCHECKED_FOLDER = "Renkan couldn't check how many files this folder holds."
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
            state.forgetUnfinished?.let { ForgetUnfinished(state, it, backups) }
            state.problem?.let { problem ->
                Text(
                    when {
                        problem != ScheduleProblem.CopyUnfinished || state.manualCleanup != null -> problem.text()
                        state.schedule?.latest in readAsMissing -> "The schedule stays on until Renkan can check the unfinished copy."
                        else -> problem.text()
                    },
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

/** How [this] room reads for a folder chosen at setup, before any copy is there. */
private fun ManualCleanup.setupWarning() = when (this) {
    ManualCleanup.Normal -> null
    ManualCleanup.NearLimit -> "This folder is close to Renkan's file limit."
    ManualCleanup.Blocked -> "Renkan can't save another backup in this folder because it has too many files."
    ManualCleanup.Unknown -> UNCHECKED_FOLDER
}

/** How [this] room reads for a running [schedule], with how to make room once the folder fills. */
private fun ManualCleanup.warning(schedule: DailySchedule) = when (this) {
    ManualCleanup.Normal -> null
    ManualCleanup.NearLimit -> "This folder is almost at Renkan's file limit, so later copies may not be saved. ${makeRoom(schedule.kept)}"
    ManualCleanup.Blocked -> {
        val last = schedule.lastSuccess?.let { "The last verified copy was saved ${it.text}." }
            ?: "No verified copy has been saved in this folder yet."
        "Renkan can't save another copy in this folder because it has too many files. $last ${makeRoom(schedule.kept)}"
    }
    ManualCleanup.Unknown -> UNCHECKED_FOLDER
}

/** What setup says about a folder where Renkan never deletes a copy, with the [kept] count when it is valid. */
private fun keepsEveryCopy(kept: Int?) = "Renkan keeps every copy it saves in this folder and never deletes one. Remove older copies by hand, " +
    "and keep ${kept?.let { "at least the newest $it" } ?: "the newest ones"}."

/** How to make room by hand, keeping the newest [kept] copies when that count can be read. */
private fun makeRoom(kept: Int?) = "To make room, use your file manager to move older copies from this schedule to another folder, or delete them." +
    (kept?.let { " Keep at least the newest $it here." } ?: "")

/** Whether [this] room's own warning says how to make room. */
private val ManualCleanup.full get() = this == ManualCleanup.NearLimit || this == ManualCleanup.Blocked

@Composable
private fun Running(state: ScheduleState, schedule: DailySchedule, backups: ScheduledBackups) {
    val manual = state.manualCleanup != null
    val warning = state.manualCleanup?.warning(schedule)
    val offered = backups.offered
    val folderFull = schedule.latest == CopyOutcome.TooLarge && schedule.limit == CopyLimit.FolderFiles
    BackupSection("Daily backup") {
        Line("Folder: ${state.folder}")
        when {
            state.paused && manual -> Line("Paused. No scheduled copies are made until you resume.")
            state.paused -> Line(PAUSED)
            else -> Line("Next copy is due ${schedule.nextDue.text}.")
        }
        when {
            schedule.kept == null -> Line("The number of copies to keep can't be read, so no copy is deleted.")
            manual -> Line("Aim to keep ${schedule.kept} copies.")
            else -> Line("Keeps the newest ${schedule.kept} copies.")
        }
        Explanation(if (schedule.notes) "Includes notes." else "Leaves out notes.")
        Explanation(if (schedule.searches) "Includes saved searches." else "Leaves out saved searches.")
        Explanation(if (schedule.encrypted) "Copies are encrypted." else "Copies aren't encrypted.")
    }
    BackupSection("Latest backup") {
        val last = schedule.lastSuccess
        when {
            last == null -> Line("No copy has been saved yet.")
            manual -> Line("Last saved and verified ${last.text}.")
            else -> Line("Last saved ${last.text}.")
        }
        val result = when {
            state.needsFolderAccess -> "Renkan lost access to this folder. Choose the same folder so Renkan can check the unfinished copy."
            manual && schedule.latest == CopyOutcome.CleanupIncomplete ->
                if (last == null) KEPT_OLDER_COPIES else "${CopyOutcome.Saved.text()} $KEPT_OLDER_COPIES"
            folderFull -> "The latest copy wasn't saved because this folder had too many files."
            state.manualCleanup == ManualCleanup.Blocked && schedule.latest == CopyOutcome.TooLarge && schedule.limit == null ->
                "The latest copy wasn't saved."
            else -> schedule.latest.text(offered, schedule.unfinished)
        }
        val status = Modifier.repositoryContent().testTag(LATEST_COPY_TAG).announceWhen(state.problem == null && state.recovery == RecoveryState.Idle)
        if (warning == null) {
            Text(result, status, style = MaterialTheme.typography.bodyMedium)
        } else {
            Column(status.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Line(result)
                Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (manual && schedule.beyondTarget == true) Line("This folder holds more of this schedule's copies than the target.")
        val crowded = manual && (folderFull || schedule.beyondTarget == true || schedule.latest == CopyOutcome.CleanupIncomplete)
        if (crowded && state.manualCleanup?.full != true) Explanation(makeRoom(schedule.kept))
        if (state.needsFolderAccess) {
            OutlinedButton(onClick = backups::chooseFolder, enabled = !state.working, modifier = Modifier.repositoryContent()) {
                Text("Restore folder access")
            }
        } else if (schedule.unfinished && schedule.latest !in readAsMissing) {
            Line("An unfinished copy is checked before the next one.")
        }
        if (state.backingUp) Line("Making a copy now…")
        if (ScheduleControl.BackUpNow in offered) {
            Button(onClick = backups::backUpNow, enabled = !state.working && !state.backingUp, modifier = Modifier.repositoryContent()) {
                Text("Back up now")
            }
            Explanation(if (manual) "The schedule never deletes copies made with Back up now." else BACK_UP_NOW_EXPLANATION)
        }
    }
    BackupSection("Schedule settings") {
        var kept by rememberSaveable(schedule.kept) { mutableStateOf((schedule.kept ?: SUGGESTED_KEPT).toString()) }
        val count = kept.toIntOrNull()?.takeIf { it in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES }
        KeptField(kept, manual) { kept = it }
        OutlinedButton(
            onClick = { count?.let(backups::keep) },
            enabled = count != null && count != schedule.kept && !state.working,
            modifier = Modifier.repositoryContent(),
        ) { Text(if (manual) "Change target" else "Change number to keep") }
        if (ScheduleControl.Pause in offered) {
            HorizontalDivider()
            OutlinedButton(
                onClick = if (state.paused) backups::resume else backups::pause,
                enabled = !state.working,
                modifier = Modifier.repositoryContent(),
            ) { Text(if (state.paused) "Resume" else "Pause") }
            Explanation("Pausing keeps the schedule's settings and copies.")
        }
        if (ScheduleControl.ChangeFolder in offered) {
            HorizontalDivider()
            OutlinedButton(onClick = backups::changeFolder, enabled = !state.working, modifier = Modifier.repositoryContent()) { Text("Change folder") }
            Explanation(if (manual) "Changing the folder leaves every copy in the current folder where it is." else OLD_FOLDER_COPIES)
        }
        if (manual) Explanation(NEVER_DELETES)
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

internal const val FORGET_UNFINISHED_TITLE = "Turn off backups and stop checking this copy?"
internal const val FORGET_UNFINISHED =
    "Renkan will stop scheduled backups and forget the unfinished copy. Files in the folder stay where they are. " +
        "The unfinished file may be incomplete."
internal const val FORGET_CLEANUP_TITLE = "Turn off backups before the check finishes?"
internal const val FORGET_CLEANUP =
    "The latest copy was saved and checked. Renkan hadn't finished checking the older copies in this folder. " +
        "It never deletes them, so every file stays where it is."
internal const val FORGET_KEY =
    "This device will also forget the schedule's key. Earlier copies open only with the recovery secret you saved at setup."

/**
 * Asks before turning off forgets [copy]. Keeping the schedule on is the default, and where the state has its own fix,
 * such as restoring folder access, that comes before forgetting.
 */
@Composable
private fun ForgetUnfinished(state: ScheduleState, copy: UnfinishedCopy, backups: ScheduledBackups) {
    AlertDialog(
        onDismissRequest = backups::keepChecking,
        title = { Text(if (copy.incomplete) FORGET_UNFINISHED_TITLE else FORGET_CLEANUP_TITLE) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (copy.incomplete) FORGET_UNFINISHED else FORGET_CLEANUP)
                if (copy.encrypted) Text(FORGET_KEY)
            }
        },
        confirmButton = { Button(onClick = backups::keepChecking) { Text("Keep checking") } },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.needsFolderAccess) {
                    OutlinedButton(
                        onClick = {
                            backups.keepChecking()
                            backups.chooseFolder()
                        },
                        enabled = !state.working,
                        modifier = Modifier.testTag(FORGET_UNFINISHED_FIX_TAG),
                    ) { Text("Restore folder access") }
                }
                TextButton(onClick = { backups.forgetUnfinished(copy) }, enabled = !state.working) {
                    Text(if (copy.incomplete) "Turn off and forget it" else "Turn off", color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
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
        if (state.manualCleanup != null) {
            Explanation(keepsEveryCopy(count))
            state.manualCleanup.setupWarning()?.let { warning ->
                val advice = if (state.manualCleanup == ManualCleanup.Unknown) "It checks again before each copy."
                else "Choose a folder with fewer files."
                Text(
                    "$warning $advice",
                    Modifier.repositoryContent().announceWhen(state.problem == null && state.recovery == RecoveryState.Idle),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        OutlinedButton(onClick = backups::chooseFolder, enabled = !state.working, modifier = Modifier.repositoryContent()) {
            Text(if (state.folder == null) "Choose a folder" else "Choose another folder")
        }
        KeptField(kept, state.manualCleanup != null) { kept = it }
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
        val ready = (encrypted || acknowledged) && state.manualCleanup != ManualCleanup.Blocked
        Button(
            onClick = { if (count != null && ready) backups.turnOn(count, notes, searches, acknowledged && !encrypted, encrypted) },
            enabled = state.folder != null && count != null && ready && !state.working,
            modifier = Modifier.repositoryContent(),
        ) { Text("Back up daily") }
    }
}

@Composable
private fun KeptField(value: String, manual: Boolean, onChange: (String) -> Unit) {
    val valid = value.toIntOrNull()?.let { it in FEWEST_KEPT_COPIES..MOST_KEPT_COPIES } == true
    OutlinedTextField(
        value = value,
        onValueChange = { typed -> onChange(typed.filter(Char::isDigit).take(3)) },
        modifier = Modifier.repositoryContent(),
        label = { Text(if (manual) "Target number of copies" else "Copies to keep") },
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

/** Outcomes whose own text says that an unfinished copy keeps the schedule on. */
private val readAsMissing = setOf(CopyOutcome.FolderGone, CopyOutcome.KeyLost)

/** How [this] outcome reads where only the [offered] controls are shown, with a copy left [unfinished] or not. */
internal fun CopyOutcome.text(offered: Set<ScheduleControl>, unfinished: Boolean = false) = when {
    this == CopyOutcome.FolderGone && unfinished ->
        "Renkan can't find the backup folder, so no new copy can be made. The last saved copy was in that folder. The " +
            "unfinished copy there is kept, and Renkan tries again while it's open. Turning off asks before it forgets that copy."
    this == CopyOutcome.KeyLost && unfinished ->
        "This schedule's key is gone from the device's secret store, so no new encrypted copy can be made. No unencrypted " +
            "copy was written. Earlier copies still open with the recovery secret shown at setup. The unfinished copy is " +
            "kept, and Renkan tries again while it's open. Turning off asks before it forgets that copy."
    this == CopyOutcome.KeyUnavailable && ScheduleControl.BackUpNow !in offered ->
        "The latest copy wasn't made because this schedule's recovery secret can't be read from the device's secret store. " +
            "No unencrypted copy was written. Unlock or allow the secret store, and Renkan tries again while it's open. If the " +
            "secret is gone, turn the schedule off and set it up again. Earlier copies still open with the recovery secret shown at setup."
    this == CopyOutcome.LostAccess && ScheduleControl.ChangeFolder !in offered ->
        "The latest copy failed because Renkan can no longer use the folder. Turn the schedule off, then set it up again with a folder."
    this == CopyOutcome.FolderUnsupported && ScheduleControl.ChangeFolder !in offered ->
        "No copy is made in this folder because its storage can't say how much space is free. Turn the schedule off, then " +
            "set it up again with a folder on this device's own storage, on Android 11 or later."
    this == CopyOutcome.FolderGone && ScheduleControl.ChangeFolder !in offered ->
        "The backup folder no longer exists, so no new copy can be made. The last saved copy was in that folder. Turn the " +
            "schedule off, then set it up again with another folder."
    else -> text()
}

internal fun CopyOutcome.text() = when (this) {
    CopyOutcome.None -> "No copy has been made in this folder yet."
    CopyOutcome.Saved -> "The latest copy was saved and checked."
    CopyOutcome.CleanupIncomplete -> "Some files from an earlier attempt or older copies could not be removed yet. Renkan checks them again next time."
    CopyOutcome.Interrupted -> "The app stopped during the latest copy. Earlier copies were left alone."
    CopyOutcome.KeyUnavailable ->
        "The latest copy wasn't made because this schedule's recovery secret can't be read from the device's secret store. " +
            "No unencrypted copy was written. Unlock or allow the secret store, then choose Back up now. If the secret is " +
            "gone, turn the schedule off and set it up again. Earlier copies still open with the recovery secret shown at setup."
    CopyOutcome.CapacityUnavailable -> "The latest copy waits until other work ends and free space can be checked."
    CopyOutcome.TooLarge -> "The library is larger than a copy can hold on this device."
    CopyOutcome.Full -> "There was not enough disk space for the latest copy."
    CopyOutcome.LostAccess -> "The latest copy failed because Renkan can no longer use the folder. Choose another one with Change folder."
    CopyOutcome.Invalid -> "The latest copy didn't read back as written, so it doesn't count."
    CopyOutcome.Failed -> "The latest copy failed."
    CopyOutcome.FolderUnsupported ->
        "No copy is made in this folder because its storage can't say how much space is free. Choose another one with Change folder."
    CopyOutcome.FolderGone ->
        "The backup folder no longer exists, so no new copy can be made. The last saved copy was in that folder. Choose another one with Change folder."
    CopyOutcome.KeyLost ->
        "This schedule's key is gone from the device's secret store, so no new encrypted copy can be made. No unencrypted copy " +
            "was written. Earlier copies still open with the recovery secret shown at setup. Turn the schedule off, then set it up again."
}

private fun ScheduleProblem.text() = when (this) {
    ScheduleProblem.NeedsAcknowledgement -> "Confirm that you've read the warning first."
    ScheduleProblem.KeptOutOfRange -> "Keep from $FEWEST_KEPT_COPIES to $MOST_KEPT_COPIES copies."
    ScheduleProblem.NoFolder -> "Choose a folder first."
    ScheduleProblem.FolderUnusable -> "Renkan can't write copies to that folder. Choose another one."
    ScheduleProblem.FolderUnsupported ->
        "That folder's storage can't say how much space is free, so Renkan can't keep copies there. Choose a folder on this " +
            "device's own storage, on Android 11 or later."
    ScheduleProblem.RestoreAccessFailed -> "Renkan couldn't restore access. Select the original backup folder and allow access."
    ScheduleProblem.SettingsUnreadable -> "The schedule's settings could not be read."
    ScheduleProblem.SettingsFailed -> "The schedule's settings could not be read or saved."
    ScheduleProblem.CopyUnfinished -> "A copy is still being checked. Try again later."
    ScheduleProblem.UnfinishedCopyChanged -> "The unfinished copy changed before you answered, so the schedule is still on. It is shown as it is now."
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
