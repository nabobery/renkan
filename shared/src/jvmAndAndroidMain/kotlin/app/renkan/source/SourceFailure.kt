package app.renkan.source

import java.io.IOException

/** A source did not answer because of [problem]. [detail] is what an extension said about it, only to be shown. */
class SourceFailure(override val problem: SourceProblem, val detail: String? = null, cause: Throwable? = null) :
    IOException(listOfNotNull(problem.name, detail).joinToString(": "), cause),
    HasSourceProblem
