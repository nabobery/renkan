package app.renkan.library.refresh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** How the periodic job is kept as the settings say. */
class RefreshJobSyncTest {
    private val daily = RefreshJobSpec(1.days, RefreshJobNetwork.Unmetered, batteryNotLow = true)
    private val calls = mutableListOf<String>()

    private fun sync(wanted: RefreshJobSpec?, pending: RefreshJobSpec?, accepted: Boolean = true) = syncRefreshJob(
        wanted,
        pending,
        schedule = { calls += "schedule ${it.every}"; accepted },
        cancel = { calls += "cancel" },
    )

    @Test
    fun anOffScheduleCancelsTheJob() {
        assertEquals(RefreshJobSync.Cancelled, sync(null, daily))
        assertEquals(listOf("cancel"), calls)
    }

    @Test
    fun aJobAsTheSettingsSayIsLeftAlone() {
        assertEquals(RefreshJobSync.Unchanged, sync(daily, daily))
        assertEquals(emptyList(), calls)
    }

    @Test
    fun aMissingOrDifferentJobIsReplaced() {
        assertEquals(RefreshJobSync.Scheduled, sync(daily, null))
        assertEquals(RefreshJobSync.Scheduled, sync(daily, daily.copy(every = 12.hours)))
        assertEquals(RefreshJobSync.Scheduled, sync(daily, daily.copy(network = RefreshJobNetwork.Any)))
        assertEquals(RefreshJobSync.Scheduled, sync(daily, daily.copy(batteryNotLow = false)))
        assertEquals(List(4) { "schedule ${1.days}" }, calls)
    }

    @Test
    fun aJobTheSystemRefusesIsReported() {
        assertEquals(RefreshJobSync.Rejected, sync(daily, null, accepted = false))
    }
}
