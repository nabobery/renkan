package app.renkan.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.viewModelFactory
import app.renkan.backup.BackupFiles
import app.renkan.library.NotificationStatus
import app.renkan.library.androidNotificationStatus
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.ui.RenkanApp
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<String?>(null)
    private val notificationStatus = MutableStateFlow(NotificationStatus.NotApplicable)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val application = application as RenkanApplication
        application.picker.attach(this)
        val backups = ViewModelProvider(this, viewModelFactory { initializer { ActivityBackups(application, application.picker.backupsFrom(this@MainActivity)) } })[ActivityBackups::class].previews
        // One recreated after a rotation already took what was shared.
        shared = savedInstanceState.let { if (it == null) intent.sharedText() else it.getString(SHARED) }
        setContent {
            RenkanApp(
                library = application.library,
                settings = application.settings,
                downloads = application.downloads.controller.collectAsState().value,
                notificationStatus = notificationStatus,
                onOpenNotificationSettings = { openNotificationSettings() },
                repositories = application.repositories,
                extensions = application.extensions,
                sources = application.sources,
                shared = shared,
                onSharedTaken = { shared = null },
                backups = backups,
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
            )
        }
    }

    override fun onStart() {
        super.onStart()
        (application as RenkanApplication).activityShown(true)
        refreshNotificationStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationStatus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshNotificationStatus()
    }

    private fun refreshNotificationStatus() {
        notificationStatus.value = androidNotificationStatus(this)
    }

    override fun onStop() {
        (application as RenkanApplication).activityShown(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.sharedText()?.let { shared = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SHARED, shared)
    }

    private fun Intent.sharedText(): String? = if (action == Intent.ACTION_SEND) getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(MAX_SEARCH_TEXT)?.toString() else null

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) (application as RenkanApplication).picker.focus(this)
    }

    private companion object {
        const val SHARED = "shared"
    }
}

/** The backups as one activity uses them. They outlive its recreation and close when it finishes. */
private class ActivityBackups(application: RenkanApplication, files: BackupFiles) : ViewModel() {
    val previews = application.backupWindows.open(viewModelScope) { application.backups.choose(files) }

    override fun onCleared() = previews.close()
}
