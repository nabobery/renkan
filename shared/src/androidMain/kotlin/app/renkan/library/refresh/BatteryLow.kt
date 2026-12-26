package app.renkan.library.refresh

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What Android's latest battery broadcast holds, for [batteryLow]. */
data class BatteryReading(val reportedLow: Boolean?, val level: Int, val scale: Int)

/**
 * Whether the battery is low: from [read] when it is made and on each [recheck], and from Android's low and okay
 * broadcasts between. Where Android does not say whether it is low, a reading taken once could say so long after it
 * stopped being true, so the job asks again each time it starts. A missing reading keeps what is known.
 */
class BatteryLow(private val read: () -> BatteryReading?) {
    private val mutableLow = MutableStateFlow(false)
    val low: StateFlow<Boolean> = mutableLow.asStateFlow()

    init {
        recheck()
    }

    fun recheck() {
        read()?.let { mutableLow.value = batteryLow(it.reportedLow, it.level, it.scale) }
    }

    fun broadcast(low: Boolean) {
        mutableLow.value = low
    }
}
