package app.renkan.library.refresh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.runBlocking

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
    fun theSettingsListenerSyncsEachChangeAndAcceptsAnUnchangedJob() = runBlocking {
        var wanted: RefreshJobSpec? = daily
        var pending: RefreshJobSpec? = null
        val changed = refreshScheduleListener { sync(wanted, pending) }
        changed()
        pending = daily
        changed()
        wanted = null
        changed()
        assertEquals(listOf("schedule ${1.days}", "cancel"), calls)
    }

    @Test
    fun theSettingsListenerReportsRejectionAndFailure() = runBlocking {
        for (result in listOf(RefreshJobSync.Rejected, RefreshJobSync.Failed)) {
            val changed = refreshScheduleListener { result }
            assertFailsWith<IllegalStateException> { changed() }
        }
    }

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
