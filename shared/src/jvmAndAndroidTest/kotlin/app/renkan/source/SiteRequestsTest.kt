package app.renkan.source

import app.renkan.library.storage.MAX_SITES
import app.renkan.library.storage.SiteOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Renkan remembers of refused requests, since an extension may report a refusal as something else or not at all. */
class SiteRequestsTest {
    private fun site(name: String) = SiteOrigin.of("https://$name.example")!!
    private val requests = SiteRequests()

    @Test
    fun refusalIsKnownToTheCallItHappenedInAndNotToTheNext() {
        val before = requests.mark()
        requests.refused(site("images"))
        assertEquals(SourceProblem.OriginNotApproved, requests.problemSince(before))
        assertNull(requests.problemSince(requests.mark()))
        assertEquals(listOf(site("images")), requests.refused.value)
    }

    @Test
    fun signInAskedForIsKnownUnlessAnAddressWasRefusedToo() {
        val before = requests.mark()
        requests.signInAsked()
        assertEquals(SourceProblem.SignInNeeded, requests.problemSince(before))
        requests.refused(site("images"))
        assertEquals(SourceProblem.OriginNotApproved, requests.problemSince(before))
    }

    @Test
    fun manyRefusedAddressesKeepTheFirstOnesAndStillCount() {
        repeat(1_000) { requests.refused(site("host$it")) }
        assertEquals(List(SiteRequests.MAX_REFUSED) { site("host$it") }, requests.refused.value)
        val before = requests.mark()
        requests.refused(site("host1000"))
        assertEquals(SourceProblem.OriginNotApproved, requests.problemSince(before))
    }

    @Test
    fun sameAddressRefusedAgainIsListedOnceAndLeavesTheListOnceApproved() {
        repeat(3) { requests.refused(site("images")) }
        requests.refused(site("scripts"))
        assertEquals(listOf(site("images"), site("scripts")), requests.refused.value)
        requests.approved(site("images"))
        assertEquals(listOf(site("scripts")), requests.refused.value)
    }

    @Test
    fun addressRefusedDuringACallIsKnownToItAlsoOnceApprovedAndNotToALaterCall() {
        requests.refused(site("images"))
        val before = requests.mark()
        assertEquals(emptySet(), requests.refusedSince(before))
        requests.refused(site("images"))
        requests.refused(site("scripts"))
        requests.approved(site("images"))
        assertEquals(setOf(site("images"), site("scripts")), requests.refusedSince(before))
        assertEquals(emptySet(), requests.refusedSince(requests.mark()))
    }

    @Test
    fun ofManyAddressesRefusedDuringACallTheLastOnesAreKnown() {
        val before = requests.mark()
        repeat(1_000) { requests.refused(site("host$it")) }
        assertEquals(List(MAX_SITES) { site("host${1_000 - MAX_SITES + it}") }.toSet(), requests.refusedSince(before))
    }
}
