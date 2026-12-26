package app.renkan.source

import app.renkan.library.storage.SiteOrigin
import java.io.IOException

/**
 * A source did not answer because of [problem]. [detail] is what an extension said about it, only to
 * be shown. [refused] are the sites Renkan did not let it ask meanwhile. [notStarted] says the source
 * could not be started under the permission it still has, so it fails so for anything until that changes.
 */
class SourceFailure(
    override val problem: SourceProblem,
    val detail: String? = null,
    cause: Throwable? = null,
    val refused: Set<SiteOrigin> = emptySet(),
    val notStarted: Boolean = false,
) :
    IOException(listOfNotNull(problem.name, detail).joinToString(": "), cause),
    HasSourceProblem
