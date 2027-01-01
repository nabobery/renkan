package app.renkan.backup

import kotlinx.coroutines.flow.StateFlow

/** Shown, and acknowledged, before a schedule of unencrypted copies is set up. */
const val UNENCRYPTED_COPY_WARNING = "Anyone with an unencrypted copy can read your library, including hidden titles and reading history."

/** The fewest copies a schedule keeps, so that a fallback remains when the newest one breaks. */
const val FEWEST_KEPT_COPIES = 2

/** The most copies a schedule keeps, which leaves room in a folder scan for copies of other schedules. */
const val MOST_KEPT_COPIES = 30

/** After this many days without a saved copy, the library says the last backup is getting old. */
const val BACKUP_GETS_OLD_AFTER_DAYS = 3

/**
 * Daily copies of the library to a folder on this device while the app is open, and recovery of an empty library from
 * the newest intact copy in a folder. Nothing in [state] holds library contents, provider errors or paths other than
 * the folder the person chose.
 */
interface ScheduledBackups {
    val state: StateFlow<ScheduleState>

    /** The most chapters and pages together that one copy holds. A larger library is refused before anything is written. */
    val rowLimit: Int

    /** The controls this device offers beyond setup, retention, turning off and recovery. A call to one left out changes nothing. */
    val offered: Set<ScheduleControl> get() = ScheduleControl.entries.toSet()

    /** Chooses a folder for a new schedule or renews access to the original folder for an interrupted Android copy. */
    fun chooseFolder()

    /**
     * Sets up a daily schedule with a target of [kept] copies in the chosen folder, with notes and saved searches only when
     * chosen. Refused unless [kept] is from [FEWEST_KEPT_COPIES] to [MOST_KEPT_COPIES] and, for unencrypted copies,
     * the person [acknowledged] [UNENCRYPTED_COPY_WARNING].
     *
     * An [encrypted] schedule needs [ScheduleState.encryptionAvailable]. Its recovery secret is kept in the device's
     * secret store before the first copy, and [ScheduleState.recoverySecret] shows it once.
     */
    fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean = false)

    /** Forgets the recovery secret shown after setup, once the person has saved it. It can't be shown again. */
    fun secretSaved()

    /** Changes the retention target, within the same bounds as [turnOn]. */
    fun keep(kept: Int)

    /**
     * Stops the schedule. Its copies stay in the folder, and none of them is deleted later. While a copy left unfinished
     * can't be checked yet, the schedule stays on, whatever the latest outcome, [CopyOutcome.FolderGone] and
     * [CopyOutcome.KeyLost] included. Then [ScheduleProblem.CopyUnfinished] says so, or, where the device lets the person
     * forget the copy, [ScheduleState.forgetUnfinished] asks them first.
     */
    fun turnOff()

    /**
     * Turns the schedule off and forgets the unfinished copy that [copy], the question [ScheduleState.forgetUnfinished]
     * asked, names. Every file stays in the folder. Changes nothing unless the schedule's records still name that copy,
     * so an answer to an earlier question can't turn off a newer schedule or forget a newer attempt.
     */
    fun forgetUnfinished(copy: UnfinishedCopy) = Unit

    /** Answers [ScheduleState.forgetUnfinished] by keeping the schedule on, which keeps checking the copy. */
    fun keepChecking() = Unit

    /**
     * Stops new copies, including the catch-up copy when a window comes to the front, until [resume]. The schedule keeps
     * its settings, its records and the copies it may delete, and stays paused when the app starts again.
     */
    fun pause()

    /** Starts a paused schedule again. It makes one copy at once if one is due, however long it was paused. */
    fun resume()

    /**
     * Asks for another folder and moves the schedule there once the folder is checked and the change is saved. Until then,
     * and when the change fails, the schedule keeps its folder. Copies already in either folder stay there, and the
     * schedule never deletes them.
     */
    fun changeFolder()

    /**
     * Makes a copy to the schedule's folder at once, also while paused, and reports how it ended in
     * [DailySchedule.latest]. It waits for a copy that has started, and a scheduled copy waits for it. The schedule never
     * deletes a copy made this way, and it doesn't change when the next scheduled copy is due. Ignored while
     * [ScheduleState.backingUp].
     */
    fun backUpNow()

    /** Checks whether a copy is due, as when a window comes to the front. Several missed days make one copy. */
    fun foreground()

    /** Asks for a folder and checks every copy in it, without changing any file. */
    fun findCopies()

    /**
     * Checks the folder of the copies found again with the recovery [secret] the person typed, so that encrypted copies
     * it opens can be recovered. A secret that opens none shows no copy and changes nothing.
     */
    fun unlockCopies(secret: String)

    /** Recovers [copy], one of the copies [RecoveryState.Found] lists, into an empty library. Nothing is merged. */
    fun recover(copy: FoundCopy)

    /** Forgets the copies found and the result of a recovery. */
    fun dismissRecovery()
}

/** A control that only some devices offer: [ScheduledBackups.pause] and [ScheduledBackups.resume], [ScheduledBackups.changeFolder] and [ScheduledBackups.backUpNow]. */
enum class ScheduleControl { Pause, ChangeFolder, BackUpNow }

/** A time, and how it reads to the person. */
data class Moment(val epochMillis: Long, val text: String)

/**
 * [scheduled] holds while a schedule is set up, [paused] while it makes no copies, [backingUp] while a copy asked for
 * with [ScheduledBackups.backUpNow] is being made, and [schedule] has what its records say when they can be read. [folder]
 * is the schedule's folder, or otherwise the folder chosen for a new one. [encryptionAvailable] holds when this device
 * has a secret store for a recovery secret, and [recoverySecret] is the secret of a new encrypted schedule until the
 * person says they saved it. Set [manualCleanup] before folder selection and while running for destinations where
 * Renkan can remove an old copy only when the folder's storage lets it move the copy aside and check it first. A null
 * value keeps the automatic cleanup presentation. [forgetUnfinished] asks whether turning off may forget a copy left
 * unfinished.
 */
data class ScheduleState(
    val loaded: Boolean = false,
    val folder: String? = null,
    val scheduled: Boolean = false,
    val paused: Boolean = false,
    val schedule: DailySchedule? = null,
    val working: Boolean = false,
    val backingUp: Boolean = false,
    val notice: BackupNotice? = null,
    val problem: ScheduleProblem? = null,
    val recovery: RecoveryState = RecoveryState.Idle,
    val encryptionAvailable: Boolean = false,
    val recoverySecret: RecoverySecretText? = null,
    val manualCleanup: ManualCleanup? = null,
    val forgetUnfinished: UnfinishedCopy? = null,
) {
    internal val needsFolderAccess: Boolean
        get() = manualCleanup != null && schedule?.unfinished == true && schedule.latest == CopyOutcome.LostAccess
}

/**
 * A copy left unfinished that turning off would forget. [incomplete] holds when the copy itself was never checked, so the
 * file may be incomplete, and is false when only removing older copies is left after a verified one. [encrypted] holds
 * for an encrypted schedule, whose key the device forgets too. Each question is for one schedule and one attempt.
 */
data class UnfinishedCopy(val incomplete: Boolean, val encrypted: Boolean, internal val attempt: String)

/**
 * The folder's file count relative to the limit for new backups, independent of the last verified save. [Unknown] when
 * the folder couldn't be listed, which never counts as room.
 */
enum class ManualCleanup { Normal, NearLimit, Blocked, Unknown }

/** Which limit a copy reported as [CopyOutcome.TooLarge] reached: the folder's file count, or the size of one copy. */
enum class CopyLimit { FolderFiles, CopySize }

/**
 * [kept] is null when the stored count is invalid, and then no copy is deleted. [limit] says why the latest copy was
 * [CopyOutcome.TooLarge], when that was recorded. [beyondTarget] says whether the folder holds more of this schedule's
 * copies than [kept], and is null when the folder couldn't be checked or the device doesn't report it.
 */
data class DailySchedule(
    val kept: Int?,
    val notes: Boolean,
    val searches: Boolean,
    val nextDue: Moment,
    val lastSuccess: Moment?,
    val latest: CopyOutcome,
    val unfinished: Boolean,
    val encrypted: Boolean = false,
    val limit: CopyLimit? = null,
    val beyondTarget: Boolean? = null,
)

/** How the latest copy ended. It never names a file, a folder or what the library holds. */
enum class CopyOutcome {
    None,
    Saved,

    /**
     * Files that should have been removed are still there: older copies beyond the number kept, or what an earlier
     * attempt left. It doesn't say whether the latest copy was saved.
     */
    CleanupIncomplete,

    /** The app stopped during a copy. */
    Interrupted,

    /** The schedule was set up to be encrypted, and this device has no key for it. */
    KeyUnavailable,

    /** Other work is using the memory a copy needs, or the free space could not be checked. */
    CapacityUnavailable,
    TooLarge,
    Full,
    LostAccess,

    /** The copy read back differently from what was written. */
    Invalid,
    Failed,

    /** The folder's storage can't report its free space, so no copy is made there. Another folder is needed. */
    FolderUnsupported,

    /**
     * The folder's provider says the folder no longer exists. Unlike [LostAccess], renewed access can't help, so another
     * folder is needed. A provider can answer a temporary failure this way, so an unfinished copy is kept.
     */
    FolderGone,

    /**
     * The device's secret store answered without the schedule's key, so no encrypted copy can be made. Unlike
     * [KeyUnavailable], unlocking the store doesn't help, so the schedule has to be set up again. An unfinished copy is
     * kept, since the store's answer can't be checked.
     */
    KeyLost,
}

/** What the library says about backups, when it needs to. */
enum class BackupNotice {
    /** The last saved copy is [BACKUP_GETS_OLD_AFTER_DAYS] days old or older. */
    Old,

    /** The latest copy failed. */
    Failed,
}

private val failedOutcomes = setOf(
    CopyOutcome.KeyUnavailable, CopyOutcome.TooLarge, CopyOutcome.Full, CopyOutcome.LostAccess, CopyOutcome.Invalid, CopyOutcome.Failed,
    CopyOutcome.FolderUnsupported, CopyOutcome.FolderGone, CopyOutcome.KeyLost,
)

/**
 * The notice the library shows for [schedule] at [now], after the one shown [before]. A copy waiting for other work or
 * one interrupted is no failure of its own, so only its age can raise a notice, but a copy that waited for other work
 * keeps a failure shown before it, unless a copy was saved since, as another window may have done.
 */
internal fun backupNotice(schedule: DailySchedule?, now: Long, before: ScheduleState? = null): BackupNotice? {
    if (schedule == null) return null
    if (schedule.latest in failedOutcomes) return BackupNotice.Failed
    val last = schedule.lastSuccess?.epochMillis
    val savedSince = last != null && last != before?.schedule?.lastSuccess?.epochMillis
    if (schedule.latest == CopyOutcome.CapacityUnavailable && before?.notice == BackupNotice.Failed && !savedSince) return BackupNotice.Failed
    if (last == null) return null
    return if (now >= backupGetsOldAt(last)) BackupNotice.Old else null
}

/** When a copy saved at [savedAt] gets old enough for the library's notice. */
internal fun backupGetsOldAt(savedAt: Long) = savedAt + BACKUP_GETS_OLD_AFTER_DAYS * 86_400_000L

/** Why an action was refused. */
enum class ScheduleProblem {
    NeedsAcknowledgement,
    KeptOutOfRange,
    NoFolder,

    /** The folder can't be used: it is missing, can't be written to, or holds the app's own files. */
    FolderUnusable,

    /** The folder's storage can't report its free space, so copies can't be kept there. */
    FolderUnsupported,
    RestoreAccessFailed,
    SettingsUnreadable,

    /** The schedule's settings could not be read, saved or started. */
    SettingsFailed,

    /** A copy left unfinished could not be checked yet, so the schedule stays on, in its folder. */
    CopyUnfinished,

    /** The unfinished copy changed, or the schedule did, before the person answered, so nothing was forgotten. */
    UnfinishedCopyChanged,

    /** The folder chosen for a change is the schedule's folder already. */
    SameFolder,

    /** Another window on the same data changed the schedule first, so the change wasn't made and the schedule is shown as it is now. */
    ChangedElsewhere,

    /**
     * The device's secret store is missing or could not keep the recovery secret, so no encrypted schedule was set up
     * or moved.
     */
    SecretStoreFailed,
}

/**
 * A copy that can be recovered: run [run] of [schedule], or, with neither, the copy [copy] made with
 * [ScheduledBackups.backUpNow], which names no schedule.
 */
data class FoundCopy(val schedule: String?, val run: Long?, val created: Moment, val copy: String? = null)

/**
 * The newest intact copy of one schedule, and the next intact one of that schedule to fall back on. The copies made with
 * [ScheduledBackups.backUpNow] form one more such pair, newest by when they were made, whichever schedule or device made
 * them.
 */
data class ScheduleCopies(val newest: FoundCopy, val fallback: FoundCopy?)

/** Why a file in the folder can't be recovered. */
enum class CopyFileProblem { Damaged, Unsupported, Unreadable, Locked }

sealed interface RecoveryState {
    data object Idle : RecoveryState
    data object Checking : RecoveryState

    /**
     * The copies of each schedule in the folder, and those made with [ScheduledBackups.backUpNow], the newest copy first,
     * so that copies of two devices' schedules stay apart. [unusable] counts the files that failed, by reason. A failed
     * file can't tell which schedule wrote it. [wrongSecret] holds when the recovery secret typed last opened none of the
     * encrypted files. [offer] tells one search's copies from those of a later search that look the same, so that each
     * shown copy is the one a choice recovers.
     */
    data class Found(
        val schedules: List<ScheduleCopies>,
        val unusable: Map<CopyFileProblem, Int>,
        val wrongSecret: Boolean = false,
        val offer: Long = 0,
    ) : RecoveryState

    data class Recovering(val copy: FoundCopy) : RecoveryState
    data object Recovered : RecoveryState
    data class Refused(val reason: RecoveryProblem) : RecoveryState
}

enum class RecoveryProblem {
    /** Renkan recovers only into an empty library. */
    LibraryNotEmpty,
    TooLarge,

    /** Other work is using the memory recovery needs, or the free space could not be checked. */
    CapacityUnavailable,
    NotEnoughSpace,

    /** The copy changed or broke since it was checked. */
    Damaged,
    Unsupported,
    Locked,
    LostAccess,

    /** The folder holds more files than are checked at once. */
    TooManyFiles,
    Failed,
}
