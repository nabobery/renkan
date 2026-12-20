package app.renkan.android

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.renkan.backup.PickedBackup
import app.renkan.backup.PickedUri
import app.renkan.backup.RestorePicker
import app.renkan.library.access.AccessNotKeptException
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PickOwners
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class Launcher { Archive, Folder, Backup }

internal fun <U : Any> PickOwners<Launcher, U>.Owner.backupFiles(
    main: CoroutineDispatcher,
    scheme: (U) -> String?,
    document: (U) -> PickedBackup,
): RestorePicker = RestorePicker { entry ->
    withContext(main) { pick(Launcher.Backup, entry::claim) }
        ?.takeIf { scheme(it) == ContentResolver.SCHEME_CONTENT }?.let(document)
}

/**
 * The system document picker. It lives as long as the application and launches from the activity
 * last brought to the front. Each activity's picks are held by a view model of that activity, so
 * they survive its recreation, as on rotation, receive only that activity's results and end when
 * it finishes. Read access is persisted only for a result of the expected kind after the pick has
 * received it, so a pick cancelled or lost with its activity or process leaves no grant behind. A
 * backup is read once, so [backupsFrom] never persists access and leaves grants the app holds as they are.
 */
class AndroidChapterPicker(private val resolver: ContentResolver, private val documents: AndroidDocuments) : ChapterPicker {

    private val owners = PickOwners<Launcher, Uri>()

    private val ownerFactory = viewModelFactory { initializer { ActivityPicks(owners.open()) } }

    /** Registers the pickers with [activity]. Call from every `onCreate`, before the activity starts. */
    fun attach(activity: ComponentActivity) {
        val picks = ownerOf(activity)
        val archive = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { picks.deliver(Launcher.Archive, it) }
        val folder = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picks.deliver(Launcher.Folder, it) }
        val backup = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { picks.deliver(Launcher.Backup, it) }
        // Any type, because providers label CBZ files and backups inconsistently. Their content is checked.
        val launch = { launcher: Launcher ->
            when (launcher) {
                Launcher.Archive -> archive.launch(arrayOf("*/*"))
                Launcher.Folder -> folder.launch(null)
                Launcher.Backup -> backup.launch(arrayOf("*/*"))
            }
            true
        }
        picks.attach(launch)
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) = picks.focus()

            override fun onDestroy(owner: LifecycleOwner) = picks.detach(launch)
        })
    }

    /** Launches the next picks from [activity], which the user has brought to the front. */
    fun focus(activity: ComponentActivity) = ownerOf(activity).focus()

    /** Picks backups from [activity], also after its recreation and while another one is in front. */
    fun backupsFrom(activity: ComponentActivity): RestorePicker =
        ownerOf(activity).backupFiles(Dispatchers.Main.immediate, Uri::getScheme) { PickedUri(resolver, it) }

    /** The choice stays temporary until a schedule is confirmed. */
    internal suspend fun pickBackupTree(): String? = launch(Launcher.Folder)
        ?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(it) }
        ?.toString()

    override suspend fun pickArchive(): LocalDocument? = pick(isTree = false)

    override suspend fun pickFolder(): LocalDocument? = pick(isTree = true)

    private suspend fun pick(isTree: Boolean): LocalDocument? {
        val uri = launch(if (isTree) Launcher.Folder else Launcher.Archive) ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || DocumentsContract.isTreeUri(uri) != isTree) return null
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            throw AccessNotKeptException(uri.lastPathSegment ?: uri.toString())
        }
        return documents.describePicked(uri, isTree)
    }

    private suspend fun launch(launcher: Launcher): Uri? = withContext(Dispatchers.Main.immediate) { owners.pick(launcher) }

    private fun ownerOf(activity: ComponentActivity): PickOwners<Launcher, Uri>.Owner =
        ViewModelProvider(activity, ownerFactory)[ActivityPicks::class].owner

    /** One activity's picks, kept across its recreation and retired when it finishes. */
    private class ActivityPicks(val owner: PickOwners<Launcher, Uri>.Owner) : ViewModel() {
        override fun onCleared() = owner.retire()
    }
}
