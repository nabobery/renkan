package app.renkan.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import app.renkan.ui.RenkanApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val application = application as RenkanApplication
        application.picker.attach(this)
        setContent {
            val reader by application.library.reader.collectAsState()
            BackHandler(enabled = reader != null) { application.library.closeChapter() }
            RenkanApp(application.library)
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) (application as RenkanApplication).picker.focus(this)
    }
}
