package app.renkan.backup

import kotlinx.coroutines.flow.StateFlow

/** Shown, and acknowledged, before a schedule of unencrypted copies is set up. */
const val UNENCRYPTED_COPY_WARNING = "Anyone with an unencrypted copy can read your library, including hidden titles and reading history."

/** The fewest copies a schedule keeps, so that a fallback remains when the newest one breaks. */
const val FEWEST_KEPT_COPIES = 2

/** The most copies a schedule keeps, which leaves room in a folder scan for copies of other schedules. */
const val MOST_KEPT_COPIES = 30

/**
 * Daily copies of the library to a folder on this device while the app is open, and recovery of an empty library from
 * the newest intact copy in a folder. Nothing in [state] holds library contents, provider errors or paths other than
 * the folder the person chose.
 */
interface ScheduledBackups {
    val state: StateFlow<ScheduleState>

    /** The most chapters and pages together that one copy holds. A larger library is refused before anything is written. */
    val rowLimit: Int

    /** Asks for the folder a new schedule writes to. Ignored while a schedule is on. */
    fun chooseFolder()

    /**
     * Sets up a daily schedule to the chosen folder that keeps [kept] copies, with notes and saved searches only when
     * chosen. Refused unless [kept] is from [FEWEST_KEPT_COPIES] to [MOST_KEPT_COPIES] and, for unencrypted copies,
     * the person [acknowledged] [UNENCRYPTED_COPY_WARNING].
     *
     * An [encrypted] schedule needs [ScheduleState.encryptionAvailable]. Its recovery secret is kept in the device's
     * secret store before the first copy, and [ScheduleState.recoverySecret] shows it once.
     */
    fun turnOn(kept: Int, notes: Boolean, searches: Boolean, acknowledged: Boolean, encrypted: Boolean = false)

    /** Forgets the recovery secret shown after setup, once the person has saved it. It can't be shown again. */
    fun secretSaved()

    /** Changes how many copies the schedule keeps, within the same bounds as [turnOn]. */
    fun keep(kept: Int)

    /**
     * Stops the schedule. Its copies stay in the folder, and none of them is deleted later. While a copy left unfinished
     * can't be checked yet, the schedule stays on and [ScheduleProblem.CopyUnfinished] says so.
     */
    fun turnOff()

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

/** A time, and how it reads to the person. */
data class Moment(val epochMillis: Long, val text: String)

/**
 * [scheduled] holds while a schedule is set up, and [schedule] has what its records say when they can be read. [folder]
 * is the schedule's folder, or otherwise the folder chosen for a new one. [encryptionAvailable] holds when this device
 * has a secret store for a recovery secret, and [recoverySecret] is the secret of a new encrypted schedule until the
 * person says they saved it.
 */
data class ScheduleState(
    val loaded: Boolean = false,
    val folder: String? = null,
    val scheduled: Boolean = false,
    val schedule: DailySchedule? = null,
    val working: Boolean = false,
    val problem: ScheduleProblem? = null,
    val recovery: RecoveryState = RecoveryState.Idle,
    val encryptionAvailable: Boolean = false,
    val recoverySecret: RecoverySecretText? = null,
)

/** [kept] is null when the stored count is invalid, and then no copy is deleted. */
data class DailySchedule(
    val kept: Int?,
    val notes: Boolean,
    val searches: Boolean,
    val nextDue: Moment,
    val lastSuccess: Moment?,
    val latest: CopyOutcome,
    val unfinished: Boolean,
    val encrypted: Boolean = false,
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
}

/** Why an action was refused. */
enum class ScheduleProblem {
    NeedsAcknowledgement,
    KeptOutOfRange,
    NoFolder,

    /** The folder can't be used: it is missing, can't be written to, or holds the app's own files. */
    FolderUnusable,

    /** The schedule's settings could not be read, saved or started. */
    SettingsFailed,

    /** A copy left unfinished could not be checked yet, so the schedule stays on. */
    CopyUnfinished,

    /** The device's secret store is missing or could not keep the recovery secret, so no encrypted schedule was set up. */
    SecretStoreFailed,
}

/** A copy that can be recovered, identified by its schedule and run. */
data class FoundCopy(val schedule: String, val run: Long, val created: Moment)

/** The newest intact copy of one schedule, and the next intact one of that schedule to fall back on. */
data class ScheduleCopies(val newest: FoundCopy, val fallback: FoundCopy?)

/** Why a file in the folder can't be recovered. */
enum class CopyFileProblem { Damaged, Unsupported, Unreadable, Locked }

sealed interface RecoveryState {
    data object Idle : RecoveryState
    data object Checking : RecoveryState

    /**
     * The copies of each schedule in the folder, the schedule with the newest copy first, so that copies of two devices
     * stay apart. [unusable] counts the files that failed, by reason. A failed file can't tell which schedule wrote it.
     * [wrongSecret] holds when the recovery secret typed last opened none of the encrypted files.
     */
    data class Found(val schedules: List<ScheduleCopies>, val unusable: Map<CopyFileProblem, Int>, val wrongSecret: Boolean = false) : RecoveryState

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
