package app.renkan.source

import app.renkan.library.storage.MAX_SITES
import app.renkan.library.storage.SiteOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What became of one website source's requests, as Renkan saw it. An extension may report a refusal
 * as something else, or go on as if nothing happened.
 */
internal class SiteRequests {
    private val mutableRefused = MutableStateFlow(emptyList<SiteOrigin>())

    /** The sites it asked for that nobody approved, from the first on. Later ones are left out once there are [MAX_REFUSED]. */
    val refused: StateFlow<List<SiteOrigin>> = mutableRefused.asStateFlow()

    /** How often each happened. Guarded by this. */
    private var refusals = 0L
    private var signInsAsked = 0L

    /** Which of the refusals was the last of each site, from the one refused longest ago on. At most [MAX_SITES]. Guarded by this. */
    private val lastRefusals = LinkedHashMap<SiteOrigin, Long>()

    /** A moment between requests, to be compared with a later one. */
    class Mark internal constructor(internal val refusals: Long, internal val signInsAsked: Long)

    @Synchronized
    fun mark() = Mark(refusals, signInsAsked)

    @Synchronized
    fun refused(site: SiteOrigin) {
        refusals++
        lastRefusals.remove(site)
        lastRefusals[site] = refusals
        if (lastRefusals.size > MAX_SITES) lastRefusals.remove(lastRefusals.keys.first())
        mutableRefused.update { if (site in it || it.size == MAX_REFUSED) it else it + site }
    }

    @Synchronized
    fun signInAsked() {
        signInsAsked++
    }

    /** [site] may be used from now on. */
    fun approved(site: SiteOrigin) = mutableRefused.update { it - site }

    /** What the person can do about a call that failed and began at [mark], or null when nothing here stood in its way. */
    @Synchronized
    fun problemSince(mark: Mark): SourceProblem? = when {
        refusals > mark.refusals -> SourceProblem.OriginNotApproved
        signInsAsked > mark.signInsAsked -> SourceProblem.SignInNeeded
        else -> null
    }

    /** The sites refused since [mark], also those approved by now. */
    @Synchronized
    fun refusedSince(mark: Mark): Set<SiteOrigin> = lastRefusals.filterValues { it > mark.refusals }.keys.toSet()

    companion object {
        const val MAX_REFUSED = 8
    }
}
