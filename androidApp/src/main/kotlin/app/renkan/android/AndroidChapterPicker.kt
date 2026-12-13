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
import app.renkan.library.access.AccessNotKeptException
import app.renkan.library.access.ChapterPicker
import app.renkan.library.access.LocalDocument
import app.renkan.library.access.PickOwners
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The system document picker. It lives as long as the application and launches from the activity
 * last brought to the front. Each activity's picks are held by a view model of that activity, so
 * they survive its recreation, as on rotation, receive only that activity's results and end when
 * it finishes. Read access is persisted only for a result of the expected kind after the pick has
 * received it, so a pick cancelled or lost with its activity or process leaves no grant behind.
 */
class AndroidChapterPicker(private val resolver: ContentResolver, private val documents: AndroidDocuments) : ChapterPicker {

    /** Launchers keyed false for a document and true for a tree. */
    private val owners = PickOwners<Boolean, Uri>()

    private val ownerFactory = viewModelFactory { initializer { ActivityPicks(owners.open()) } }

    /** Registers the pickers with [activity]. Call from every `onCreate`, before the activity starts. */
    fun attach(activity: ComponentActivity) {
        val picks = ownerOf(activity)
        val document = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { picks.deliver(false, it) }
        val tree = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picks.deliver(true, it) }
        // Any type, because providers label CBZ files inconsistently. Indexing checks the content.
        val launch = { isTree: Boolean ->
            if (isTree) tree.launch(null) else document.launch(arrayOf("*/*"))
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

    override suspend fun pickArchive(): LocalDocument? = pick(isTree = false)

    override suspend fun pickFolder(): LocalDocument? = pick(isTree = true)

    private suspend fun pick(isTree: Boolean): LocalDocument? {
        val uri = withContext(Dispatchers.Main.immediate) { owners.pick(isTree) } ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || DocumentsContract.isTreeUri(uri) != isTree) return null
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            throw AccessNotKeptException(uri.lastPathSegment ?: uri.toString())
        }
        return documents.describePicked(uri, isTree)
    }

    private fun ownerOf(activity: ComponentActivity): PickOwners<Boolean, Uri>.Owner =
        ViewModelProvider(activity, ownerFactory)[ActivityPicks::class].owner

    /** One activity's picks, kept across its recreation and retired when it finishes. */
    private class ActivityPicks(val owner: PickOwners<Boolean, Uri>.Owner) : ViewModel() {
        override fun onCleared() = owner.retire()
    }
}
