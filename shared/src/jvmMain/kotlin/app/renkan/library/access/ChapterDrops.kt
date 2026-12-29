package app.renkan.library.access

import app.renkan.library.LibraryActivity
import app.renkan.library.LocalLibrary
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What was dropped on the window: the paths the system gave for it, on this computer, a mounted volume or
 * a network share, or why nothing can be added from it.
 */
sealed interface DroppedItems {
    data class Local(val paths: List<Path>) : DroppedItems

    data class Refused(val reason: String) : DroppedItems
}

/**
 * The files and folders this drop holds. Only the system's list of files counts, whichever volume or
 * share its paths are on, a Windows UNC path included. A web address, a list of addresses or text is
 * refused without being read, so nothing dropped is ever fetched. Reading the list touches no file.
 */
fun Transferable.droppedItems(): DroppedItems {
    if (!isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return DroppedItems.Refused(NOT_LOCAL)
    val listed = try {
        getTransferData(DataFlavor.javaFileListFlavor) as? List<*>
    } catch (_: Exception) {
        null
    } ?: return DroppedItems.Refused(NOT_LOCAL)
    val paths = listed.map { file -> (file as? File)?.toPath()?.takeIf { it.isAbsolute } ?: return DroppedItems.Refused(NOT_LOCAL) }
    return DroppedItems.Local(paths)
}

/**
 * The chapter picker, which answers a pick with a dropped file or folder instead of showing its dialog,
 * so a drop is added by the same action that adds what the dialog chose. The dropped path is described
 * when it is picked, inside that action, as the dialog's choice is.
 *
 * Only a pick of the offer's kind made while its gate admits it takes the offer: [ChapterDrops] admits
 * a pick only while the library is adding, so a relink or a link never receives a dropped file and
 * opens its own dialog. The library doesn't say which adding action a pick belongs to, so when a person
 * starts **Add CBZ file** or **Add folder** at the moment a drop offers its path, that action may add
 * the dropped file or folder in place of opening its dialog. It adds only what was dropped.
 */
class DropPicker internal constructor(
    private val dialogs: ChapterPicker,
    private val describePath: (Path) -> LocalDocument,
    private val lookupTimeout: Duration,
    private val lookups: Executor = PATH_LOOKUPS.asExecutor(),
) : ChapterPicker {
    constructor(dialogs: ChapterPicker) : this(dialogs, PathDocuments::describe, PATH_LOOKUP_TIMEOUT)

    /**
     * A dropped [path], waiting to be picked as a folder when [isFolder] or as an archive otherwise.
     * Once a pick takes it, [outcome] completes when describing it ended: with null when it was
     * described or the pick stopped first, or with why it can't be added, for its drop to show.
     */
    internal class Offer(val path: Path, val isFolder: Boolean, val admits: () -> Boolean) {
        val outcome = CompletableDeferred<String?>()
    }

    private val offered = AtomicReference<Offer?>(null)

    override suspend fun pickArchive(): LocalDocument? {
        val offer = take(folder = false) ?: return dialogs.pickArchive()
        return describe(offer)
    }

    override suspend fun pickFolder(): LocalDocument? {
        val offer = take(folder = true) ?: return dialogs.pickFolder()
        return describe(offer)
    }

    /** Offers [path] to the next pick of its kind that [admits] lets take it. */
    internal fun offer(path: Path, isFolder: Boolean, admits: () -> Boolean): Offer = Offer(path, isFolder, admits).also { offered.set(it) }

    /** Takes [offer] back if no pick took it, and says whether it was still waiting. */
    internal fun withdraw(offer: Offer): Boolean = offered.compareAndSet(offer, null)

    /** The waiting offer, when it is of the kind asked for and its gate admits this pick. Any other pick leaves it waiting. */
    private fun take(folder: Boolean): Offer? {
        while (true) {
            val offer = offered.get() ?: return null
            if (offer.isFolder != folder || !offer.admits()) return null
            if (offered.compareAndSet(offer, null)) return offer
        }
    }

    /**
     * Describes the dropped path as [lookUpPath] does. When that fails, or the path became a folder or
     * stopped being one since it was dropped, the pick ends as a closed dialog ends it, and the offer's
     * [Offer.outcome] says why for its drop to show.
     */
    private suspend fun describe(offer: Offer): LocalDocument? {
        var refusal: String? = null
        try {
            val document = lookUpPath(offer.path, lookupTimeout, lookups) { describePath(offer.path) }
            if (document.isFolder == offer.isFolder) return document
            refusal = "“${offer.path.displayName()}” changed before it could be added. Drop it again."
            return null
        } catch (failure: PathLookupException) {
            refusal = failure.refusal
            return null
        } finally {
            offer.outcome.complete(refusal)
        }
    }
}

/** Whether a drop is being added, and the refusal of the last drop, which stays shown until it is dismissed or another drop is added. */
data class DropState(val importing: Boolean = false, val refusal: String? = null)

/**
 * Adds one file or folder dropped on the library window through [library]'s own actions, which pick it
 * from [picker]. Exactly one regular CBZ or ZIP file or one folder is accepted, on this computer, a
 * mounted volume or a network share. A link is followed to what it leads to, as the picker follows it.
 * What the path is gets read off the calling thread, and a share that doesn't answer within
 * [lookupTimeout] is refused as unreachable. Anything else, more than one item, and a drop while an
 * action or another drop runs, are refused before anything is read or written. A chapter open in a
 * window of its own leaves the library free to add, so only a chapter [library] shows in place of the
 * library refuses a drop.
 */
class ChapterDrops internal constructor(
    private val library: LocalLibrary,
    private val picker: DropPicker,
    private val scope: CoroutineScope,
    private val readAttributes: (Path) -> BasicFileAttributes,
    private val lookupTimeout: Duration = PATH_LOOKUP_TIMEOUT,
    private val lookups: Executor = PATH_LOOKUPS.asExecutor(),
) {
    constructor(library: LocalLibrary, picker: DropPicker, scope: CoroutineScope) : this(
        library, picker, scope, { path -> Files.readAttributes(path, BasicFileAttributes::class.java) },
    )

    private val mutableState = MutableStateFlow(DropState())
    val state: StateFlow<DropState> = mutableState.asStateFlow()

    private val importing = AtomicBoolean(false)

    /** Numbers each drop, so a refusal reached late never replaces the refusal of a later drop. */
    private val attempts = AtomicLong()

    /** The drop whose refusal is shown, or the latest drop that started. Guarded by [attempts]. */
    private var shownAttempt = 0L

    /** Adds what [transferable] holds. False when the drop was refused. */
    fun drop(transferable: Transferable): Boolean = when (val items = transferable.droppedItems()) {
        is DroppedItems.Local -> drop(items.paths)
        is DroppedItems.Refused -> refuse(attempts.incrementAndGet(), items.reason)
    }

    /** Adds the one file or folder in [paths]. False when the drop was refused. */
    fun drop(paths: List<Path>): Boolean {
        val attempt = attempts.incrementAndGet()
        val path = paths.singleOrNull() ?: return refuse(attempt, ONE_AT_A_TIME)
        if (library.reader.value != null) return refuse(attempt, READING)
        if (!library.state.value.canStartAction || !importing.compareAndSet(false, true)) return refuse(attempt, BUSY)
        synchronized(attempts) {
            shownAttempt = attempt
            mutableState.update { it.copy(importing = true, refusal = null) }
        }
        scope.launch {
            try {
                add(attempt, path)
            } finally {
                // Under the lock a new drop publishes under, so this never hides a drop admitted meanwhile.
                synchronized(attempts) {
                    importing.set(false)
                    mutableState.update { it.copy(importing = false) }
                }
            }
        }
        return true
    }

    fun dismiss() = mutableState.update { it.copy(refusal = null) }

    private suspend fun add(attempt: Long, path: Path) {
        val name = path.displayName()
        val attributes = try {
            lookUpPath(path, lookupTimeout, lookups) { readAttributes(path) }
        } catch (failure: PathLookupException) {
            refuse(attempt, failure.refusal)
            return
        }
        val isFolder = when {
            attributes.isDirectory -> true
            attributes.isRegularFile && name.isArchiveName() -> false
            else -> {
                refuse(attempt, "“$name” isn't a CBZ or ZIP file or a folder.")
                return
            }
        }
        // Only an adding action may take the offer, so a relink or a link admitted meanwhile shows its own dialog.
        val offer = picker.offer(path, isFolder) { library.state.value.activity == LibraryActivity.Adding }
        try {
            if (isFolder) library.addFolder() else library.addFile()
            // An action that was not admitted leaves the offer waiting. One that was admitted takes it.
            if (library.state.value.activity != LibraryActivity.Adding && picker.withdraw(offer)) {
                refuse(attempt, BUSY)
                return
            }
            library.state.first { it.activity == null }
            // Another add was running when this one was asked for, and it could not take the offer.
            if (picker.withdraw(offer)) {
                refuse(attempt, BUSY)
                return
            }
            // Some add took the offer, maybe one admitted after this drop saw the library idle, so wait for what came of describing it.
            offer.outcome.await()?.let { refuse(attempt, it) }
        } finally {
            picker.withdraw(offer)
        }
    }

    /** Shows why drop [attempt] was refused, unless a later drop already started or was refused. */
    private fun refuse(attempt: Long, reason: String): Boolean {
        synchronized(attempts) {
            if (attempt >= shownAttempt) {
                shownAttempt = attempt
                mutableState.update { it.copy(refusal = reason) }
            }
        }
        return false
    }

    private fun String.isArchiveName() = endsWith(".cbz", ignoreCase = true) || endsWith(".zip", ignoreCase = true)
}

/** Looking up a dropped or chosen path failed, and [refusal] tells the person why. It is an [IOException], as reading the path would fail. */
internal open class PathLookupException(val refusal: String, cause: Throwable? = null) : IOException(refusal, cause)

private class PathLookupTimeout(refusal: String, override val started: Boolean) : PathLookupException(refusal), LocationTimeout

private fun Path.displayName(): String = fileName?.toString() ?: toString()

private enum class LookupState { Waiting, Running, Abandoned }

/**
 * Runs [lookUp], which reads what [path] is, on [lookups], one of [PATH_LOOKUPS] unless a test says
 * otherwise, and waits at most [timeout] for it. A path on a share that stopped answering can hold its
 * thread until the system gives up, and an interrupt doesn't free it, so that thread is left to finish
 * alone while the caller goes on. A lookup still waiting for a thread when its caller gives up never
 * starts, and its refusal says so instead of blaming the path. A failure, or no answer in time, is
 * thrown as a [PathLookupException] that says what went wrong.
 */
internal suspend fun <T : Any> lookUpPath(
    path: Path,
    timeout: Duration,
    lookups: Executor = PATH_LOOKUPS.asExecutor(),
    lookUp: () -> T,
): T {
    val name = path.displayName()
    val result = CompletableDeferred<T>()
    val state = AtomicReference(LookupState.Waiting)
    lookups.execute { if (state.compareAndSet(LookupState.Waiting, LookupState.Running)) result.completeWith(runCatching(lookUp)) }
    var neverStarted = false
    val found = try {
        withTimeoutOrNull(timeout) { result.await() }
    } catch (failure: NoSuchFileException) {
        throw PathLookupException("“$name” can't be found.", failure)
    } catch (failure: AccessDeniedException) {
        throw PathLookupException("Renkan isn't allowed to read “$name”.", failure)
    } catch (failure: FileSystemException) {
        val reason = failure.reason?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
        throw PathLookupException(if (reason == null) "Renkan can't read “$name”." else "Renkan can't read “$name”: $reason.", failure)
    } catch (failure: IOException) {
        throw PathLookupException("Renkan can't read “$name”.", failure)
    } finally {
        neverStarted = state.compareAndSet(LookupState.Waiting, LookupState.Abandoned)
    }
    if (found != null) return found
    throw PathLookupTimeout(
        if (neverStarted) {
            LocationTimeout.NOTICE
        } else {
            "“$name” can't be reached. Check that its drive or network share is connected."
        },
        started = !neverStarted,
    )
}

/** How many lookups of dropped paths may run at once, so ones a dead share holds can't take more threads than this. */
internal const val PATH_LOOKUP_THREADS = 2

internal val PATH_LOOKUPS: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PATH_LOOKUP_THREADS)

/** How long reading what a dropped path is may take before its volume or share counts as unreachable. */
internal val PATH_LOOKUP_TIMEOUT: Duration = 15.seconds

private const val NOT_LOCAL = "Only files and folders can be added, not web addresses or text."
private const val ONE_AT_A_TIME = "Drop one file or folder at a time."
private const val BUSY = "Wait for the current action to finish, then drop again."
private const val READING = "Close the chapter to add files."
