package app.renkan.library.refresh

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import kotlinx.coroutines.flow.StateFlow

/** Whether the battery is low, from Android's battery broadcasts, from the moment it is made until it is closed. */
class AndroidBattery(private val context: Context) : AutoCloseable {
    private val battery = BatteryLow(::reading)
    val low: StateFlow<Boolean> = battery.low

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_LOW -> battery.broadcast(low = true)
                Intent.ACTION_BATTERY_OKAY -> battery.broadcast(low = false)
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    /** Reads the battery again, as a job does when it starts. */
    fun recheck() = battery.recheck()

    private fun reading(): BatteryReading? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { changed ->
        val reported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && changed.hasExtra(BatteryManager.EXTRA_BATTERY_LOW)) {
            changed.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
        } else {
            null
        }
        BatteryReading(reported, changed.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), changed.getIntExtra(BatteryManager.EXTRA_SCALE, -1))
    }

    override fun close() = context.unregisterReceiver(receiver)
}
