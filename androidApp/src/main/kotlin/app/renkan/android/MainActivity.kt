package app.renkan.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.renkan.ui.RenkanApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val application = application as RenkanApplication
        application.picker.attach(this)
        setContent {
            RenkanApp(
                library = application.library,
                repositories = application.repositories,
                extensions = application.extensions,
                sources = application.sources,
                backHandler = { enabled, onBack -> BackHandler(enabled, onBack) },
            )
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) (application as RenkanApplication).picker.focus(this)
    }
}
