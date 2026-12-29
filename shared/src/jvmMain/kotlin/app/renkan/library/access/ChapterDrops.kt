package app.renkan.library.access

import app.renkan.library.LibraryActivity
import app.renkan.library.LocalLibrary
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What was dropped on the window: paths on this computer, or why nothing can be added from it. */
sealed interface DroppedItems {
    data class Local(val paths: List<Path>) : DroppedItems

    data class Refused(val reason: String) : DroppedItems
}

/**
 * The files and folders this drop holds. Only the system's list of files counts. A web address, a
 * list of addresses or text is refused without being read, so nothing dropped is ever fetched.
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
class DropPicker(private val dialogs: ChapterPicker) : ChapterPicker {

    /** A dropped [path], waiting to be picked as a folder when [isFolder] or as an archive otherwise. */
    internal class Offer(val path: Path, val isFolder: Boolean, val admits: () -> Boolean)

    private val offered = AtomicReference<Offer?>(null)

    override suspend fun pickArchive(): LocalDocument? = take(folder = false)?.let { describe(it) } ?: dialogs.pickArchive()

    override suspend fun pickFolder(): LocalDocument? = take(folder = true)?.let { describe(it) } ?: dialogs.pickFolder()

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

    private suspend fun describe(offer: Offer): LocalDocument {
        val document = withContext(Dispatchers.IO) { PathDocuments.describe(offer.path) }
        if (document.isFolder != offer.isFolder) throw NoSuchFileException(offer.path.toString(), null, "It was replaced.")
        return document
    }
}

/** Whether a drop is being added, and the refusal of the last drop, which stays shown until it is dismissed or another drop is added. */
data class DropState(val importing: Boolean = false, val refusal: String? = null)

/**
 * Adds one file or folder dropped on the library window through [library]'s own actions, which pick it
 * from [picker]. Exactly one regular CBZ or ZIP file or one folder on this computer is accepted. A
 * link is followed to what it leads to, as the picker follows it. Anything else, more than one item,
 * and a drop while an action or another drop runs, are refused before anything is read or written. A
 * chapter open in a window of its own leaves the library free to add, so only a chapter [library]
 * shows in place of the library refuses a drop.
 */
class ChapterDrops internal constructor(
    private val library: LocalLibrary,
    private val picker: DropPicker,
    private val scope: CoroutineScope,
    private val readAttributes: suspend (Path) -> BasicFileAttributes,
) {
    constructor(library: LocalLibrary, picker: DropPicker, scope: CoroutineScope) : this(
        library, picker, scope, { path -> withContext(Dispatchers.IO) { Files.readAttributes(path, BasicFileAttributes::class.java) } },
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
                mutableState.update { it.copy(importing = false) }
                importing.set(false)
            }
        }
        return true
    }

    fun dismiss() = mutableState.update { it.copy(refusal = null) }

    private suspend fun add(attempt: Long, path: Path) {
        val name = path.fileName?.toString() ?: path.toString()
        val attributes = try {
            readAttributes(path)
        } catch (_: NoSuchFileException) {
            refuse(attempt, "“$name” can't be found.")
            return
        } catch (_: IOException) {
            refuse(attempt, "Renkan can't read “$name”.")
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
            if (picker.withdraw(offer)) refuse(attempt, BUSY)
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

private const val NOT_LOCAL = "Only files and folders on this computer can be added."
private const val ONE_AT_A_TIME = "Drop one file or folder at a time."
private const val BUSY = "Wait for the current action to finish, then drop again."
private const val READING = "Close the chapter to add files."
