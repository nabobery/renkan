package app.renkan.backup

import app.renkan.backup.PreviewProblem.Incomplete
import app.renkan.backup.PreviewProblem.NotEnoughMemory
import app.renkan.backup.PreviewProblem.TooLarge
import app.renkan.backup.PreviewProblem.Unavailable
import app.renkan.backup.PreviewProblem.Unreadable
import app.renkan.backup.PreviewProblem.UnsupportedFormat
import app.renkan.library.LibraryCategory
import app.renkan.library.LibraryState
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterContainerException
import app.renkan.reader.ResourceBudget
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Decodes the staged copy of a backup, which can be opened more than once. */
internal fun interface BackupDecode {
    suspend fun decode(sourceApp: AndroidBackupApp?, open: () -> InputStream): BackupDecoding
}

/** Aidoku's files stay off here until an export from its unmodified app shows how it stores locks and categories. */
internal fun previewDecode(limits: BackupLimits) = BackupDecode { app, open -> BackupFile(limits, readsAidoku = false).decode(app, open) }

/**
 * Previews one backup file at a time. The file is opened once and copied with [staging], which nothing
 * else uses, and every decoding reads that copy. It is given no database, grants, sources or network,
 * only the [library] as shown, so it can change none of them.
 *
 * [reservedBytes] of [memory] are held from before the file is copied until everything read from it is
 * dropped. A new choice, or closing, ends the earlier work and waits for its cleanup. Only the latest
 * choice can change [state]. Problems are reported without the failure's own text, which can name the file.
 */
class BackupController internal constructor(
    private val files: BackupFiles,
    private val staging: ArchiveStaging,
    private val library: StateFlow<LibraryState>,
    private val memory: ResourceBudget,
    private val reservedBytes: Long,
    private val scope: CoroutineScope,
    private val decode: BackupDecode,
    private val limits: BackupLimits,
    private val beforePublish: suspend () -> Unit = {},
) : BackupPreviews {

    /** [availableBytes] is the heap left beside everything else the app may hold while a backup is shown. */
    constructor(files: BackupFiles, directory: Path, library: StateFlow<LibraryState>, availableBytes: Long, scope: CoroutineScope) :
        this(files, directory, library, availableBytes, PreviewLimits.within(availableBytes), scope)

    private constructor(files: BackupFiles, directory: Path, library: StateFlow<LibraryState>, availableBytes: Long, limits: PreviewLimits, scope: CoroutineScope) : this(
        files, ArchiveStaging(directory, limits.backup.maxCompressedBytes), library, ResourceBudget(maxOf(1, availableBytes)),
        limits.reservedBytes, scope, previewDecode(limits.backup), limits.backup,
    )

    /** What one choice asks and is told, until the next choice or closing replaces it. */
    private class Session(val result: Int) {
        val namedApp = CompletableDeferred<AndroidBackupApp>()
        val selection = MutableStateFlow(PreviewSelection(DefaultGroups))
    }

    private class Refusal(val problem: PreviewProblem) : Exception()

    private val mutableState = MutableStateFlow<BackupState>(BackupState.Idle())
    override val state: StateFlow<BackupState> = mutableState.asStateFlow()

    /** The [session] until it shows nothing any more, and its [job], which first waits for all work before it. */
    private class Running(val session: Session?, val job: Job)

    /** Guards changes of [running], and is held while the state changes, so a replaced session can't write it. */
    private val lock = Any()
    private var hasEnded = false
    private var results = 0

    /** At the start, copies an ended process left are deleted, also when a choice that comes at once cancels this. */
    @OptIn(DelicateCoroutinesApi::class)
    @Volatile
    private var running = Running(
        null,
        scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                staging.clear()
            } catch (_: IOException) {
                // Tried again at the next start.
            }
        },
    )

    private val session get() = running.session

    override fun choose() = choose(files)

    /** Asks for a file with the picker of the window that shows the preview, when the app has several. */
    fun choose(files: BackupFiles) = replace(BackupState.Working(PreviewStep.Choosing)) { session ->
        val problem = try {
            files.pick()?.let { preview(session, it) }
        } catch (refusal: Refusal) {
            refusal.problem
        } catch (_: ChapterContainerException) {
            TooLarge
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Unavailable
        }
        publish(session, BackupState.Idle(problem))
    }

    override fun readAs(app: AndroidBackupApp) {
        synchronized(lock) {
            val asked = mutableState.value as? BackupState.AppNeeded ?: return
            if (app in asked.choices) session?.namedApp?.complete(app)
        }
    }

    override fun select(result: Int, group: PreviewGroup, selected: Boolean) {
        val current = synchronized(lock) { session?.takeIf { it.result == result } } ?: return
        current.selection.update { it.copy(groups = if (selected) it.groups + group else it.groups - group) }
    }

    override fun showPage(index: Int) {
        synchronized(lock) { session }?.selection?.update { it.copy(page = index) }
    }

    override fun close() {
        synchronized(lock) { startClosing() }?.cancel()
    }

    /** With [lock] held. Returns the work to cancel once it is let go of, or null when nothing is shown. */
    private fun startClosing(): Job? =
        if (session == null) null else swap(BackupState.Working(PreviewStep.Closing)) { publish(it, BackupState.Idle()) }

    /** Takes no lock, so it can be asked for while another one is held. */
    override fun current(): PreviewWork = Current(running)

    /** Forgets [latest] once its work is done, so whoever keeps this keeps nothing of the backup. */
    private inner class Current(@Volatile private var latest: Running?) : PreviewWork {
        init {
            latest?.job?.invokeOnCompletion { latest = null }
        }

        override suspend fun end() {
            val ending = latest ?: return
            val (earlier, closing) = synchronized(lock) {
                if (ending.session == null || ending.session !== session) return@synchronized null to null
                startClosing() to running.job
            }
            earlier?.cancel()
            ending.job.join()
            closing?.join()
        }
    }

    /** Closes the preview for good and returns once nothing of it is left. Call before the application quits. */
    suspend fun end() {
        val (earlier, last) = synchronized(lock) {
            val earlier = startClosing()
            hasEnded = true
            earlier to running.job
        }
        earlier?.cancel()
        last.join()
    }

    /** Shows [state] at once, then runs [block] after all earlier work has ended with its cleanup. */
    private fun replace(state: BackupState, block: suspend (Session) -> Unit) {
        synchronized(lock) { swap(state, block) }?.cancel()
    }

    /**
     * With [lock] held. Returns the earlier work, which the caller cancels only once it let go of [lock]:
     * cancelling runs the earlier work's cancellation handlers at once, and closing a provider's file there
     * can block. Returns null once the preview has ended.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun swap(state: BackupState, block: suspend (Session) -> Unit): Job? {
        if (hasEnded) return null
        val earlier = running.job
        val next = Session(++results)
        // Started even when it is cancelled first, so whatever waits for it also waits for the work before it.
        val job = scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { earlier.join() }
            currentCoroutineContext().ensureActive()
            block(next)
        }
        running = Running(next, job)
        mutableState.value = state
        return earlier
    }

    private fun publish(from: Session, state: BackupState) {
        synchronized(lock) {
            if (session !== from) return
            mutableState.value = state
            if (state is BackupState.Idle) running = Running(null, running.job)
        }
    }

    /** Shows the backup until cancelled. Throws a [Refusal] when there is nothing to show. */
    private suspend fun preview(session: Session, picked: PickedBackup): Nothing {
        val reservation = memory.tryReserve(reservedBytes) ?: throw Refusal(NotEnoughMemory)
        try {
            publish(session, BackupState.Working(PreviewStep.Copying))
            val contents = picked.read { stream, size ->
                staging.withStagedCopy({ stream }) { copy ->
                    if (size != null && Files.size(copy) != size) throw Refusal(Incomplete)
                    try {
                        androidContents(decoded(session, copy), isSizeKnown = size != null, limits = limits)
                    } catch (failure: BackupRejection) {
                        throw Refusal(failure.problem.forPreview())
                    }
                }
            }
            show(session, contents)
        } finally {
            reservation.release()
        }
    }

    private suspend fun decoded(session: Session, copy: Path): BackupDecoding.Decoded {
        var app: AndroidBackupApp? = null
        while (true) {
            publish(session, BackupState.Working(PreviewStep.Reading))
            when (val result = decode.decode(app) { Files.newInputStream(copy) }) {
                is BackupDecoding.Decoded -> return result
                is BackupDecoding.Refused -> throw Refusal(result.problem.forPreview())
                is BackupDecoding.AidokuDecoded -> throw Refusal(UnsupportedFormat)
                is BackupDecoding.SourceAppNeeded -> {
                    if (app != null) throw Refusal(Unreadable)
                    publish(session, BackupState.AppNeeded(result.choices))
                    app = session.namedApp.await()
                }
            }
        }
    }

    /** Counts again whenever the selection or the library's categories change. */
    private suspend fun show(session: Session, contents: BackupContents): Nothing {
        var compared: List<LibraryCategory>? = null
        combine(session.selection, library.map { it.currentCategories }.distinctUntilChanged(), ::Pair).collectLatest { (selection, categories) ->
            if (categories != compared) withoutConflicts(session)
            compared = categories
            val preview = previewOf(contents, selection, categories)
            beforePublish()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                // Categories that changed meanwhile are counted next, and until then one just hidden must not be named.
                val isCurrent = library.value.currentCategories == categories
                publish(session, BackupState.Shown(session.result, if (isCurrent) preview else preview.copy(conflicts = null)))
            }
        }
        error("The library's state never ends.")
    }

    /** A category may have just been hidden, so its name goes before anything is counted again. */
    private fun withoutConflicts(session: Session) {
        synchronized(lock) {
            (mutableState.value as? BackupState.Shown)?.let { publish(session, it.copy(preview = it.preview.copy(conflicts = null))) }
        }
    }
}

private fun BackupProblem.forPreview(): PreviewProblem = when (this) {
    BackupProblem.AidokuDisabled, BackupProblem.UnsupportedMarkup, BackupProblem.Json,
    BackupProblem.UnsupportedGzip, BackupProblem.UnsupportedPropertyListVersion,
    -> UnsupportedFormat
    is BackupProblem.CompressedTooLarge, is BackupProblem.InflatedTooLarge, is BackupProblem.TooManyRecords, is BackupProblem.TooManySeries,
    is BackupProblem.TooLarge, is BackupProblem.TextTooLong,
    -> TooLarge
    BackupProblem.CompressedTruncated, BackupProblem.CorruptCompressedData, BackupProblem.ChecksumMismatch, BackupProblem.SizeMismatch,
    BackupProblem.TrailingData, BackupProblem.NotABackup, BackupProblem.AppContradicted, is BackupProblem.MalformedDocument,
    is BackupProblem.InvalidField, is BackupProblem.Record,
    -> Unreadable
}
