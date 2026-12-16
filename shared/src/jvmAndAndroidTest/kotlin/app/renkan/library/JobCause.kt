package app.renkan.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/**
 * What ended this job, or null when it finished normally. Await this instead of reading what a
 * completion handler stored: joining a job can return before its handlers ran.
 */
internal fun Job.cause(): Deferred<Throwable?> =
    CompletableDeferred<Throwable?>().also { cause -> invokeOnCompletion { cause.complete(it) } }
