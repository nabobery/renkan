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
    private val beforePublish: suspend () -> Unit = {},
) : BackupPreviews {

    /** [availableBytes] is the heap left beside everything else the app may hold while a backup is shown. */
    constructor(files: BackupFiles, directory: Path, library: StateFlow<LibraryState>, availableBytes: Long, scope: CoroutineScope) :
        this(files, directory, library, availableBytes, PreviewLimits.within(availableBytes), scope)

    private constructor(files: BackupFiles, directory: Path, library: StateFlow<LibraryState>, availableBytes: Long, limits: PreviewLimits, scope: CoroutineScope) : this(
        files, ArchiveStaging(directory, limits.backup.maxCompressedBytes), library, ResourceBudget(maxOf(1, availableBytes)),
        limits.reservedBytes, scope, previewDecode(limits.backup),
    )

    /** What one choice asks and is told, until the next choice or closing replaces it. */
    private class Session {
        val namedApp = CompletableDeferred<AndroidBackupApp>()
        val selection = MutableStateFlow(PreviewSelection(SupportedGroups))
    }

    private class Refusal(val problem: PreviewProblem) : Exception()

    private val mutableState = MutableStateFlow<BackupState>(BackupState.Idle())
    override val state: StateFlow<BackupState> = mutableState.asStateFlow()

    /** Guards [session] and [work], and is held while the state changes, so a replaced session can't write it. */
    private val lock = Any()
    private var session: Session? = null
    private var hasEnded = false

    /**
     * The latest work, which first waits for all before it. At the start, copies an ended process left are
     * deleted, also when a choice that comes at once cancels this.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private var work: Job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
        try {
            staging.clear()
        } catch (_: IOException) {
            // Tried again at the next start.
        }
    }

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

    override fun select(group: PreviewGroup, selected: Boolean) = changeSelection { it.copy(groups = if (selected) it.groups + group else it.groups - group) }

    override fun showPage(index: Int) = changeSelection { it.copy(page = index) }

    private fun changeSelection(change: (PreviewSelection) -> PreviewSelection) {
        synchronized(lock) { session }?.selection?.update(change)
    }

    override fun close() {
        synchronized(lock) {
            if (session == null) return
            replace(BackupState.Working(PreviewStep.Closing)) { publish(it, BackupState.Idle()) }
        }
    }

    /** Closes the preview for good and returns once nothing of it is left. Call before the application quits. */
    suspend fun end() {
        synchronized(lock) {
            close()
            hasEnded = true
            work
        }.join()
    }

    /** Shows [state] at once, then runs [block] after all earlier work has ended with its cleanup. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun replace(state: BackupState, block: suspend (Session) -> Unit) {
        synchronized(lock) {
            if (hasEnded) return
            val earlier = work
            val next = Session()
            session = next
            mutableState.value = state
            earlier.cancel()
            // Started even when it is cancelled first, so whatever waits for it also waits for the work before it.
            work = scope.launch(start = CoroutineStart.ATOMIC) {
                withContext(NonCancellable) { earlier.join() }
                currentCoroutineContext().ensureActive()
                block(next)
            }
        }
    }

    private fun publish(from: Session, state: BackupState) {
        synchronized(lock) {
            if (session !== from) return
            mutableState.value = state
            if (state is BackupState.Idle) session = null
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
                    androidContents(decoded(session, copy), isSizeKnown = size != null)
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
                publish(session, BackupState.Shown(if (isCurrent) preview else preview.copy(conflicts = null)))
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
