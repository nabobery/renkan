package app.renkan.backup

import java.io.Closeable

internal data class ScheduledCopyRequest(val encrypted: Boolean, val chapters: Int, val folder: String)

internal fun scheduledCopyRequest(argument: String?): ScheduledCopyRequest? {
    if (argument == null) return null
    val pattern = Regex("(plain|encrypted):([1-9][0-9]{0,2}):(RenkanTrial-[A-Za-z0-9]{1,32})")
    val (mode, count, folder) = requireNotNull(pattern.matchEntire(argument)).destructured
    val chapters = count.toInt()
    require(chapters <= 500)
    return ScheduledCopyRequest(mode == "encrypted", chapters, folder)
}

internal class ScheduledCopyFolder {
    private val ids = linkedSetOf<String>()
    val documents: Set<String> get() = ids

    fun created(id: String) {
        check(ids.add(id))
    }

    fun checkContents(contents: Set<String>) {
        check(contents == ids) { "Use an empty, exclusive test folder." }
    }

    fun requireCreated(id: String) = id.also { check(it in ids) }
}

internal fun withTrialCleanup(
    releaseWrite: () -> Unit,
    releaseRead: () -> Unit,
    removeWork: () -> Unit,
    trial: () -> Unit,
) {
    Closeable(removeWork).use {
        Closeable(releaseRead).use {
            Closeable(releaseWrite).use { trial() }
        }
    }
}
