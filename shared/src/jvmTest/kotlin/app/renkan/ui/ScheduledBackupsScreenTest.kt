package app.renkan.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.renkan.backup.BACKUP_GETS_OLD_AFTER_DAYS
import app.renkan.backup.BackupNotice
import app.renkan.backup.CopyFileProblem
import app.renkan.backup.CopyOutcome
import app.renkan.backup.DailySchedule
import app.renkan.backup.FoundCopy
import app.renkan.backup.Moment
import app.renkan.backup.RecoveryProblem
import app.renkan.backup.RecoverySecretText
import app.renkan.backup.RecoveryState
import app.renkan.backup.ScheduleCopies
import app.renkan.backup.ScheduleProblem
import app.renkan.backup.ScheduleState
import app.renkan.backup.ScheduledBackups
import app.renkan.backup.UNENCRYPTED_COPY_WARNING
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

@OptIn(ExperimentalTestApi::class)
class ScheduledBackupsScreenTest {
    private class FakeSchedule(initial: ScheduleState) : ScheduledBackups {
        override val state = MutableStateFlow(initial)
        override val rowLimit = 50_000
        val calls = mutableListOf<String>()
        override fun chooseFolder() { calls += "chooseFolder" }
        override fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean) {
            calls += "turnOn $kept $notes $searches $acknowledged" + if (encrypted) " encrypted" else ""
        }
        override fun secretSaved() { calls += "secretSaved" }
        override fun unlockCopies(secret: String) { calls += "unlock $secret" }
        override fun keep(kept: Int) { calls += "keep $kept" }
        override fun turnOff() { calls += "turnOff" }
        override fun pause() { calls += "pause" }
        override fun resume() { calls += "resume" }
        override fun changeFolder() { calls += "changeFolder" }
        override fun backUpNow() { calls += "backUpNow" }
        override fun foreground() { calls += "foreground" }
        override fun findCopies() { calls += "findCopies" }
        override fun recover(copy: FoundCopy) { calls += "recover ${copy.run ?: copy.copy}" }
        override fun dismissRecovery() { calls += "dismissRecovery" }
    }

    private val folder = "/private/backups/folder"
    private val running = DailySchedule(7, notes = false, searches = false, Moment(2, "tomorrow"), Moment(1, "today"), CopyOutcome.Saved, unfinished = false)

    @Test
    fun theLibraryNoticeWrapsItsActionBelowTheMessageAtLargeType() = runDesktopComposeUiTest(width = 360, height = 640) {
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                BackupNoticeBar(BackupNotice.Old, onOpen = {})
            }
        }
        val message = onNodeWithTag(BACKUP_NOTICE_TAG).assertIsDisplayed().getUnclippedBoundsInRoot()
        val action = onNodeWithText("Open Backups").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(action.top >= message.bottom && action.bottom - action.top >= 48.dp && action.right <= 360.dp)
    }

    @Test
    fun setupSeparatesContentsAndEncryptionFromRecoveryAndExport() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}, onExport = {}) }
        onNodeWithText(NO_SECRET_STORE).assertExists()
        onNodeWithText(UNENCRYPTED_COPY_WARNING).assertExists()
        onNodeWithText("Back up daily").assertIsNotEnabled()
        val headings = onAllNodes(isHeading()).fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text }
        assertEquals(listOf("Daily backup is off", "Copy contents", "Encryption", "Recover a library", "Export for another app"), headings)
    }

    @Test
    fun aPausedScheduleKeepsTheLastSuccessAndOffersAnIndependentRetry() = runComposeUiTest {
        val failed = running.copy(latest = CopyOutcome.Full)
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, paused = true, schedule = failed))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("Last saved today.").assertExists()
        onNodeWithText("The latest copy failed because the folder's disk is too full.").assertExists()
        onNodeWithText("Back up now").performScrollTo().performClick()
        assertEquals(listOf("backUpNow"), schedule.calls)
        onNodeWithText("Resume").assertIsEnabled()
        onNodeWithText("Latest backup").assert(isHeading())
        onNodeWithText("Schedule settings").assert(isHeading())
    }

    @Test
    fun onlyTheWrongSecretIsAnnouncedWhileTheLastBackupAndSettingsProblemStayVisible() = runComposeUiTest {
        val locked = RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1), wrongSecret = true)
        val schedule = FakeSchedule(ScheduleState(loaded = true, schedule = running, problem = ScheduleProblem.SameFolder, recovery = locked))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        onNodeWithText("That is already the schedule's folder.").assertExists()
        onNodeWithTag(LATEST_COPY_TAG).assertExists()
        onAllNodes(polite).assertCountEquals(1)
        onNode(polite).assert(hasText("That recovery secret doesn't open", substring = true))
        schedule.state.value = schedule.state.value.copy(recovery = RecoveryState.Idle)
        onNode(polite).assert(hasText("That is already the schedule's folder."))
        schedule.state.value = schedule.state.value.copy(problem = null)
        onNodeWithTag(LATEST_COPY_TAG).assert(polite)
    }

    @Test
    fun theTypedSecretStaysOutOfSavedStateAndTextSemantics() = runComposeUiTest {
        val locked = RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1))
        val schedule = FakeSchedule(ScheduleState(loaded = true, recovery = locked))
        val saved = SaveableStateRegistry(null) { true }
        setContent {
            CompositionLocalProvider(LocalSaveableStateRegistry provides saved) {
                ScheduledBackupsScreen(schedule, onBack = {})
            }
        }
        val typed = "synthetic-recovery-value"
        onNodeWithText("Recovery secret", substring = true).performScrollTo().performTextReplacement(typed)
        onNodeWithText("Open encrypted copies").assertIsEnabled()
        val field = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password), useUnmergedTree = true).fetchSemanticsNode()
        assertFalse(typed in field.config[SemanticsProperties.EditableText].text)
        assertFalse(typed in runOnIdle { saved.performSave() }.toString())
        assertFalse(typed in field.config.getOrNull(SemanticsProperties.InputText)?.text.orEmpty())
    }

    @Test
    fun tabReachesTheNewestCopyThenItsFallbackAfterChoosingAFolder() = runDesktopComposeUiTest(width = 360, height = 640) {
        val schedule = FakeSchedule(ScheduleState(loaded = true, scheduled = true, folder = folder, schedule = running))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ScheduledBackupsScreen(schedule, onBack = {})
            }
        }
        onNodeWithText("Turn off").requestFocus().performKeyInput { pressKey(Key.Tab) }
        val choose = onNodeWithText("Choose a folder to recover from")
        choose.assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf("findCopies"), schedule.calls)
        schedule.state.value = schedule.state.value.copy(recovery = RecoveryState.Checking)
        choose.assertIsNotEnabled()
        val pair = ScheduleCopies(FoundCopy("s", 4, Moment(4, "Monday")), FoundCopy("s", 3, Moment(3, "Sunday")))
        schedule.state.value = schedule.state.value.copy(recovery = RecoveryState.Found(listOf(pair), emptyMap()))
        choose.performKeyInput { pressKey(Key.Tab) }
        onNodeWithText("Recover the copy from Monday").assertIsFocused().assertIsDisplayed().performKeyInput { pressKey(Key.Tab) }
        val fallback = onNodeWithText("Recover the earlier copy from Sunday").assertIsFocused().assertIsDisplayed()
        val bounds = fallback.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 48.dp && bounds.left >= 0.dp && bounds.right <= 360.dp && bounds.bottom <= 640.dp)
        fallback.performKeyInput { pressKey(Key.Enter) }
        assertEquals(listOf("findCopies", "recover 3"), schedule.calls)
    }

    @Test
    fun theWarningBlocksTheFirstScheduleUntilAcknowledged() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true))
        setContent { RenkanApp(darkTheme = false, schedule = schedule) }
        onNodeWithText("More").performClick()
        onNodeWithText("Backups").performClick()
        onNodeWithText(UNENCRYPTED_COPY_WARNING).performScrollTo().assertExists()
        onNodeWithText("A copy holds a library of up to 50,000 chapters and pages together. A larger library is refused before anything is written.")
            .performScrollTo().assertExists()
        val turnOn = onNodeWithText("Back up daily")
        turnOn.performScrollTo().assertIsNotEnabled()
        schedule.state.value = ScheduleState(loaded = true, folder = folder)
        waitForIdle()
        turnOn.assertIsNotEnabled()
        onNodeWithText("I understand").performScrollTo().performClick()
        turnOn.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("turnOn 7 false false true"), schedule.calls)
        onNodeWithContentDescription("Back to More").performClick()
        onNodeWithText("Backups").assertExists()
    }

    @Test
    fun aKeptCountOutsideTheRangeCannotBeChosen() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("I understand").performScrollTo().performClick()
        val field = onNodeWithText("Copies to keep", substring = true)
        val turnOn = onNodeWithText("Back up daily")
        for (count in listOf("1", "0", "31")) {
            field.performScrollTo().performTextReplacement(count)
            turnOn.performScrollTo().assertIsNotEnabled()
        }
        field.performTextReplacement("2")
        turnOn.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("turnOn 2 false false true"), schedule.calls)
    }

    @Test
    fun theOnlyChoicesAreNotesSearchesAndTheAcknowledgement() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        val toggles = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)).fetchSemanticsNodes()
        val labels = toggles.map { node -> node.config.getOrNull(SemanticsProperties.Text)?.joinToString() ?: node.children.joinToString { it.config.getOrNull(SemanticsProperties.Text)?.joinToString().orEmpty() } }
        assertEquals(listOf("Include notes", "Include saved searches", "I understand"), labels)
        onNodeWithText("Include notes").performScrollTo().performClick()
        onNodeWithText("I understand").performScrollTo().performClick()
        onNodeWithText("Back up daily").performScrollTo().performClick()
        assertEquals(listOf("turnOn 7 true false true"), schedule.calls)
    }

    @Test
    fun aFailureAfterASuccessShowsBothWithoutThePath() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, schedule = running.copy(latest = CopyOutcome.LostAccess)))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("Folder: $folder").assertExists()
        onNodeWithText("Last saved today.").assertExists()
        for (outcome in CopyOutcome.entries) {
            schedule.state.value = schedule.state.value.copy(schedule = running.copy(latest = outcome))
            waitForIdle()
            val shown = onNodeWithTag(LATEST_COPY_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
            assertEquals(outcome.text(running.encrypted), shown)
            assertFalse(folder in shown || "/" in shown || "backups" in shown, shown)
        }
        assertFalse("saved" in CopyOutcome.CleanupIncomplete.text().lowercase(), "A failed attempt can end with cleanup left to do.")
        onNodeWithText("Setting up again starts a separate schedule, which never deletes the earlier schedule's copies.").performScrollTo().assertExists()
        onNodeWithText("Change number to keep").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Copies to keep", substring = true).performScrollTo().performTextReplacement("1")
        onNodeWithText("Change number to keep").assertIsNotEnabled()
        onNodeWithText("Copies to keep", substring = true).performTextReplacement("9")
        onNodeWithText("Change number to keep").assertIsEnabled().performClick()
        onNodeWithText("Turn off").performScrollTo().performClick()
        assertEquals(listOf("keep 9", "turnOff"), schedule.calls)
    }

    @Test
    fun recoveryNamesTheFallbackAndTheUnusableFilesAndRefusesInFixedWords() = runComposeUiTest {
        val newest = ScheduleCopies(FoundCopy("s", 4, Moment(4, "Monday")), FoundCopy("s", 3, Moment(3, "Sunday")))
        val other = ScheduleCopies(FoundCopy("t", 9, Moment(2, "Saturday")), fallback = null)
        val schedule = FakeSchedule(
            ScheduleState(loaded = true, recovery = RecoveryState.Found(listOf(newest, other), mapOf(CopyFileProblem.Damaged to 1))),
        )
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("The newest intact copy is from Monday, run 4.").performScrollTo().assertExists()
        onNodeWithText("If it can't be used, the next intact copy is from Sunday, run 3.").assertExists()
        onNodeWithText("Another schedule's newest intact copy is from Saturday, run 9.").performScrollTo().assertExists()
        onNodeWithText("No other intact copy of that schedule is there to fall back on.").assertExists()
        onNodeWithText("1 file in this folder can't be used: 1 damaged or incomplete.").performScrollTo().assertExists()
        onNodeWithText("Files that can't be used may include copies newer than the ones offered.").performScrollTo().assertExists()
        onNodeWithText("Recover the copy from Saturday").performScrollTo().performClick()
        onNodeWithText("Recover the earlier copy from Saturday").assertDoesNotExist()
        onNodeWithText("Recover the copy from Monday").performScrollTo().performClick()
        onNodeWithText("Recover the earlier copy from Sunday").performScrollTo().performClick()
        onNodeWithText("Dismiss").performScrollTo().performClick()
        assertEquals(listOf("recover 9", "recover 4", "recover 3", "dismissRecovery"), schedule.calls)
        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Refused(RecoveryProblem.LibraryNotEmpty))
        waitForIdle()
        val shown = onNodeWithTag(RECOVERY_STATUS_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertEquals("The library isn't empty. Renkan recovers only into an empty library and never merges a copy.", shown)
        onNodeWithText("Recover the copy from Monday").assertDoesNotExist()
    }

    @Test
    fun aCopyTooLargeToEncryptSaysEncryptedCopiesHoldLessAndAMissingSecretSaysWhatToDo() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, schedule = running.copy(latest = CopyOutcome.TooLarge)))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        fun shown() = onNodeWithTag(LATEST_COPY_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertEquals("The library is larger than a copy can hold on this device.", shown())
        schedule.state.value = schedule.state.value.copy(schedule = running.copy(latest = CopyOutcome.TooLarge, encrypted = true))
        waitForIdle()
        assertEquals(
            "The library is larger than an encrypted copy can hold on this device, which is 64 MiB of copy data. " +
                "A schedule set up again without encryption can hold up to 256 MiB.",
            shown(),
        )
        schedule.state.value = schedule.state.value.copy(schedule = running.copy(latest = CopyOutcome.KeyUnavailable, encrypted = true))
        waitForIdle()
        assertEquals(
            "The latest copy wasn't made because this schedule's recovery secret can't be read from the device's secret store. " +
                "No unencrypted copy was written. Unlock or allow the secret store, then choose Back up now. If the secret is " +
                "gone, turn the schedule off and set it up again. Earlier copies still open with the recovery secret shown at setup.",
            shown(),
        )
    }

    @Test
    fun theEncryptionChoiceSaysEncryptedCopiesHoldLess() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, encryptionAvailable = true))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        val limit = "Encrypted copies hold up to 64 MiB of copy data, and copies without encryption up to 256 MiB."
        onNodeWithText(limit).performScrollTo().assertExists()
        onNodeWithText("Encrypt copies").performScrollTo().performClick()
        onNodeWithText(limit).performScrollTo().assertExists()
    }

    @Test
    fun encryptionStartsOffAndChoosingItReplacesTheWarning() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, encryptionAvailable = true))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText(UNENCRYPTED_COPY_WARNING).performScrollTo().assertExists()
        val turnOn = onNodeWithText("Back up daily")
        turnOn.performScrollTo().assertIsNotEnabled()
        onNodeWithText("Encrypt copies").performScrollTo().assertIsOff().performClick()
        onNodeWithText(ENCRYPTED_COPY_NOTE).performScrollTo().assertExists()
        onNodeWithText(UNENCRYPTED_COPY_WARNING).assertDoesNotExist()
        onNodeWithText("I understand").assertDoesNotExist()
        turnOn.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("turnOn 7 false false false encrypted"), schedule.calls)
    }

    @Test
    fun withoutASecretStoreTheScreenSaysSoAndKeepsTheWarning() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, encryptionAvailable = false))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText(NO_SECRET_STORE).performScrollTo().assertExists()
        onNodeWithText("Encrypt copies").assertDoesNotExist()
        onNodeWithText(UNENCRYPTED_COPY_WARNING).performScrollTo().assertExists()
        onNodeWithText("I understand").performScrollTo().performClick()
        onNodeWithText("Back up daily").performScrollTo().performClick()
        assertEquals(listOf("turnOn 7 false false true"), schedule.calls)
    }

    @Test
    fun theRecoverySecretIsShownUntilThePersonSavesIt() = runComposeUiTest {
        val secret = RecoverySecretText("secret-text-for-the-screen")
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, schedule = running.copy(encrypted = true), recoverySecret = secret))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("Save your recovery secret").assertExists()
        assertEquals(secret.text, onNodeWithTag(RECOVERY_SECRET_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString())
        onNodeWithText("Renkan can't show it again", substring = true).assertExists()
        onNodeWithText("Copies are encrypted.").performScrollTo().assertExists()
        onNodeWithText("I've saved it").performScrollTo().performClick()
        assertEquals(listOf("secretSaved"), schedule.calls)
        schedule.state.value = schedule.state.value.copy(recoverySecret = null)
        waitForIdle()
        onNodeWithTag(RECOVERY_SECRET_TAG).assertDoesNotExist()
        assertFalse(secret.text in secret.toString())
    }

    @Test
    fun encryptedCopiesAskForTheRecoverySecretAndSayWhenItIsWrong() = runComposeUiTest {
        val locked = RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 2))
        val schedule = FakeSchedule(ScheduleState(loaded = true, recovery = locked))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("This folder has no intact copy.").performScrollTo().assertExists()
        onNodeWithText("2 files in this folder can't be used: 2 encrypted.").performScrollTo().assertExists()
        val open = onNodeWithText("Open encrypted copies")
        open.performScrollTo().assertIsNotEnabled()
        onNodeWithText("Recovery secret", substring = true).performScrollTo().performTextReplacement("typed")
        open.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("unlock typed"), schedule.calls)
        onNodeWithText("That recovery secret doesn't open", substring = true).assertDoesNotExist()
        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Checking)
        waitForIdle()
        schedule.state.value = ScheduleState(loaded = true, recovery = locked.copy(wrongSecret = true))
        waitForIdle()
        onNodeWithText("That recovery secret doesn't open the encrypted copies in this folder. Check it and try again.").performScrollTo().assertExists()
        open.performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("unlock typed", "unlock typed"), schedule.calls)
        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Damaged to 1)))
        waitForIdle()
        onNodeWithText("Open encrypted copies").assertDoesNotExist()
    }

    @Test
    fun aTypedSecretIsClearedForAnotherFolderOrARefusal() = runComposeUiTest {
        val locked = RecoveryState.Found(emptyList(), mapOf(CopyFileProblem.Locked to 1))
        val schedule = FakeSchedule(ScheduleState(loaded = true, recovery = locked))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        val open = onNodeWithText("Open encrypted copies")
        onNodeWithText("Recovery secret", substring = true).performScrollTo().performTextReplacement("typed")
        onNodeWithText("Choose a folder to recover from").performScrollTo().performClick()
        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Checking)
        waitForIdle()
        schedule.state.value = ScheduleState(loaded = true, recovery = locked)
        waitForIdle()
        open.performScrollTo().assertIsNotEnabled()
        onNodeWithText("Recovery secret", substring = true).performScrollTo().performTextReplacement("typed")
        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Refused(RecoveryProblem.Failed))
        waitForIdle()
        schedule.state.value = ScheduleState(loaded = true, recovery = locked)
        waitForIdle()
        open.performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun copiesMadeWithBackUpNowAreOfferedWithoutARunNumber() = runComposeUiTest {
        val made = ScheduleCopies(FoundCopy(null, null, Moment(5, "Tuesday"), "a"), FoundCopy(null, null, Moment(1, "Friday"), "b"))
        val runs = ScheduleCopies(FoundCopy("s", 4, Moment(4, "Monday")), fallback = null)
        val other = ScheduleCopies(FoundCopy("t", 9, Moment(2, "Saturday")), fallback = null)
        val schedule = FakeSchedule(ScheduleState(loaded = true, recovery = RecoveryState.Found(listOf(made, runs, other), emptyMap())))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("The newest intact copy is from Tuesday, made with Back up now.").performScrollTo().assertExists()
        onNodeWithText("If it can't be used, the next intact copy is from Friday, made with Back up now.").assertExists()
        onNodeWithText("A schedule's newest intact copy is from Monday, run 4.").performScrollTo().assertExists()
        onNodeWithText("Another schedule's newest intact copy is from Saturday, run 9.").performScrollTo().assertExists()
        onNodeWithText("Recover the copy from Tuesday").performScrollTo().performClick()
        onNodeWithText("Recover the earlier copy from Friday").performScrollTo().performClick()
        onNodeWithText("Recover the copy from Monday").performScrollTo().performClick()
        assertEquals(listOf("recover a", "recover b", "recover 4"), schedule.calls)

        schedule.state.value = ScheduleState(loaded = true, recovery = RecoveryState.Found(listOf(runs, made.copy(fallback = null)), emptyMap()))
        waitForIdle()
        onNodeWithText("The newest intact copy is from Monday, run 4.").performScrollTo().assertExists()
        onNodeWithText("The newest intact copy made with Back up now is from Tuesday.").performScrollTo().assertExists()
        onNodeWithText("No other intact copy made with Back up now is there to fall back on.").assertExists()
    }

    @Test
    fun anUnreadableScheduleOffersOnlyTurningItOff() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, problem = ScheduleProblem.SettingsFailed))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("The schedule's settings could not be read or saved.").assertExists()
        onNodeWithText("Back up daily").assertDoesNotExist()
        onNodeWithText("Back up now").assertDoesNotExist()
        onNodeWithText("Change folder").assertDoesNotExist()
        onNodeWithText("Pause").assertDoesNotExist()
        onNodeWithText("Change number to keep").assertDoesNotExist()
        onNodeWithText("Turn off").performScrollTo().performClick()
        assertEquals(listOf("turnOff"), schedule.calls)
    }

    @Test
    fun aScheduleCanBePausedResumedAndMovedAndSaysWhatHappensToTheOldCopies() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, schedule = running))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText("Next copy is due tomorrow.").assertExists()
        onNodeWithText(OLD_FOLDER_COPIES).performScrollTo().assertExists()
        onNodeWithText("Pause").performScrollTo().performClick()
        onNodeWithText("Change folder").performScrollTo().performClick()
        schedule.state.value = schedule.state.value.copy(paused = true)
        waitForIdle()
        onNodeWithText("Pause").assertDoesNotExist()
        onNodeWithText("Next copy is due tomorrow.").assertDoesNotExist()
        onNodeWithText("Paused. No scheduled copies are made until you resume. Resuming makes one copy if one is due.").assertExists()
        onNodeWithText("Resume").performScrollTo().performClick()
        schedule.state.value = schedule.state.value.copy(working = true)
        waitForIdle()
        onNodeWithText("Resume").assertIsNotEnabled()
        onNodeWithText("Change folder").assertIsNotEnabled()
        assertEquals(listOf("pause", "changeFolder", "resume"), schedule.calls)
        schedule.state.value = schedule.state.value.copy(working = false, problem = ScheduleProblem.SameFolder)
        waitForIdle()
        onNodeWithText("That is already the schedule's folder.").assertExists()
    }

    @Test
    fun backUpNowCallsThroughAndWaitsWhileACopyIsMade() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, schedule = running))
        setContent { ScheduledBackupsScreen(schedule, onBack = {}) }
        onNodeWithText(BACK_UP_NOW_EXPLANATION).performScrollTo().assertExists()
        onNodeWithText("Back up now").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf("backUpNow"), schedule.calls)
        schedule.state.value = schedule.state.value.copy(backingUp = true)
        waitForIdle()
        onNodeWithText("Back up now").assertIsNotEnabled()
        onNodeWithText("Making a copy now…").assertExists()
        schedule.state.value = schedule.state.value.copy(backingUp = false, paused = true)
        waitForIdle()
        onNodeWithText("Back up now").assertIsEnabled()
    }

    @Test
    fun theLibrarySaysWhenTheLastBackupIsOldOrFailedAndOpensBackups() = runComposeUiTest {
        val schedule = FakeSchedule(ScheduleState(loaded = true, folder = folder, scheduled = true, schedule = running))
        setContent { RenkanApp(darkTheme = false, schedule = schedule) }
        onNodeWithTag(BACKUP_NOTICE_TAG).assertDoesNotExist()
        schedule.state.value = schedule.state.value.copy(notice = BackupNotice.Old)
        waitForIdle()
        val old = onNodeWithTag(BACKUP_NOTICE_TAG).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString()
        assertEquals("Your last backup is $BACKUP_GETS_OLD_AFTER_DAYS or more days old.", old)
        schedule.state.value = schedule.state.value.copy(notice = BackupNotice.Failed)
        waitForIdle()
        onNodeWithText("Your latest backup failed.").assertExists()
        onNodeWithText("Open Backups").performClick()
        onNodeWithText("Back up now").performScrollTo().assertExists()
        onNodeWithContentDescription("Back to library").performClick()
        schedule.state.value = schedule.state.value.copy(notice = null)
        waitForIdle()
        onNodeWithTag(BACKUP_NOTICE_TAG).assertDoesNotExist()
    }
}
