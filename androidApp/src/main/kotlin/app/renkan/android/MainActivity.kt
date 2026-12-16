package app.renkan.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.renkan.source.MAX_SEARCH_TEXT
import app.renkan.ui.RenkanApp

class MainActivity : ComponentActivity() {
    private var shared by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val application = application as RenkanApplication
        application.picker.attach(this)
        // One recreated after a rotation already took what was shared.
        shared = savedInstanceState.let { if (it == null) intent.sharedText() else it.getString(SHARED) }
        setContent {
            RenkanApp(
                library = application.library,
                repositories = application.repositories,
                extensions = application.extensions,
                sources = application.sources,
                shared = shared,
                onSharedTaken = { shared = null },
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
            )
        }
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
