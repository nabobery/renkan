package app.renkan.capacity

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowManager

/**
 * A blank screen that keeps the screen on, so that a capacity run is measured with its own process as the top
 * app, as a restore the person started would be. It exists only in the device test APK.
 */
class ForegroundActivity : Activity() {

    /** How many times this activity left the resumed state. Read it on the main thread. */
    var pauses = 0
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(View(this))
    }

    override fun onPause() {
        pauses++
        super.onPause()
    }
}
