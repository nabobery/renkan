package app.renkan.capacity

/** What one measurement is called, in the result and in the runs that compare them. */
object TimingNames {
    const val ImportWrite = "importWrite"

    /**
     * A proxy for a reader's save: how long a category made inside the import's write waits for its listing.
     * [ReadingPlaceSave] times the save itself.
     */
    const val CompetingSave = "competingSave"

    /**
     * How long a reading-place save asked for inside the import's write takes, from the ask until its own write
     * returns: the save a reader makes, through `LibraryDatabase.saveReadingPosition`. A merge saves a place in
     * one of its local chapters. A fresh restore writes into an empty library, so the same save waits its turn and
     * then finds no chapter, which is why no reader's save can wait behind a restore.
     */
    const val ReadingPlaceSave = "readingPlaceSave"

    /** From a listing request during the write until any newer listing is published after commit. */
    const val PostCommitPublication = "postCommitPublication"

    /** From the commit of the import's write until the library shows what it imported. */
    const val FirstListing = "firstListing"

    const val BookmarkRelist = "bookmarkRelist"
    const val Rescan = "rescan"
    const val MixedRescan = "mixedRescan"

    /** The same rescan of a library that holds only the local chapters. */
    const val ControlRescan = "localOnlyRescan"

    /** Opening the library of the control rescan and binding its local chapters, which the rescan alone leaves out. */
    const val ControlSetup = "controlSetup"

    /** Writing and binding the local chapters of a merge. */
    const val LocalChapters = "localChapters"

    /** Closing a library and opening it again in this process. */
    const val Reopen = "reopen"

    const val Integrity = "integrityCheck"
    const val ForeignKeys = "foreignKeyCheck"
}

/** One ask of a capacity, in numbers only, with how long into the run it came. */
data class RestoreUsageRow(
    val phase: String,
    val atMillis: Long,
    val physicalBytes: Long,
    val inflatedBytes: Long,
    val records: Long,
    val titles: Long,
    val chapters: Long,
    val history: Long,
    val assignments: Long,
    val categories: Long,
    val sources: Long,
    val searches: Long,
    val maxChapters: Long,
    val residentTitles: Long,
    val residentChapters: Long,
    val residentCategories: Long,
    val residentHistory: Long,
    val projectedCharacters: Long,
    val largestTitleCharacters: Long,
)

/** One ask of the merge capacity, in numbers only, with the limits it had to fit in. */
data class MergeUsageRow(
    val phase: String,
    val atMillis: Long,
    val effects: Long,
    val titles: Long,
    val chapters: Long,
    val residentChapters: Long,
    val maxQueries: Long,
    val maxRows: Long,
    val maxTextBytes: Long,
    val maxTitleBytes: Long,
    val maxKeptBytes: Long,
)

/** Whether the disk the library writes to had room for what the run added. */
data class DiskGate(val freeBytes: Long, val neededBytes: Long, val passed: Boolean)

/** The check a foreground run records: whether the activity that held it in front stayed on top throughout. */
internal const val CHECK_STAYED_IN_FRONT = "stayedInFront"

/** Everything one capacity run measured, and how it went. It names no file and holds no text of a library. */
internal data class CapacityResult(
    val platform: String,
    val heapClassMiB: Long,
    val maxMemory: Long,
    /** The heap the app would have for a library on this class, which is what the shares are taken from. */
    val productionAvailableBytes: Long,
    val availableBytes: Long,
    /** What the preview and a fresh restore of this run may reserve. */
    val previewShareBytes: Long,
    /** What the comparisons of this run may reserve, which is 0 where no merge is offered. */
    val mergeShareBytes: Long,
    /** The most that the comparisons held at once, which is less than the share whenever nothing is compared. */
    val mergeReservedPeakBytes: Long,
    /** What the run took of the heap above its class, and held for its whole length. */
    val ballastBytes: Long,
    /** What the platform names as the heap of a regular and of a large app, or null where it names neither. */
    val memoryClassMiB: Long?,
    val largeMemoryClassMiB: Long?,
    val scenario: String,
    val shape: String,
    val chapters: Int,
    val seed: Long,
    val run: Int,
    val outcome: String,
    val passed: Boolean,
    val reason: String?,
    val timings: Map<String, Long>,
    val sqliteProfile: SqliteProfile?,
    val memory: Map<String, Peak>,
    val disk: DiskPeaks,
    val freeBytesDb: Long,
    val freeBytesStaging: Long,
    val expected: ExpectedCounts,
    val found: ExpectedCounts,
    val restoreUsage: List<RestoreUsageRow>,
    val mergeUsage: List<MergeUsageRow>,
    val checks: Map<String, Boolean>,
) {

    /** Whether the requested import or merge committed successfully. */
    val admitted: Boolean get() = outcome == OUTCOME_IMPORTED || outcome == OUTCOME_MERGED

    val initialDbBytes: Long get() = disk.initialDb

    /** What the growth of the database may have needed beside it, with room to spare and a fixed reserve. */
    val diskGate: DiskGate get() {
        val grown = maxOf(0L, disk.dbPlusJournal - disk.initialDb)
        val needed = grown + grown / 4 + RESERVE_BYTES
        return DiskGate(freeBytesDb, needed, freeBytesDb >= needed)
    }

    /** This run as it counts when the activity that held it in front [stayed] on top throughout, and failed when it did not. */
    fun heldInFront(stayed: Boolean): CapacityResult = if (stayed) this else copy(
        passed = false,
        reason = listOfNotNull(reason, "the activity that held the run in front left the top").joinToString("; "),
        checks = checks + (CHECK_STAYED_IN_FRONT to false),
    )

    /** One JSON object on one line, so that runs can be appended and read back without a parser of their own. */
    fun toJsonLine(): String = JsonLine().apply {
        obj {
            name("platform"); str(platform)
            name("heapClassMiB"); num(heapClassMiB)
            name("maxMemory"); num(maxMemory)
            name("productionAvailableBytes"); num(productionAvailableBytes)
            name("availableBytes"); num(availableBytes)
            name("previewShareBytes"); num(previewShareBytes)
            name("mergeShareBytes"); num(mergeShareBytes)
            name("mergeReservedPeakBytes"); num(mergeReservedPeakBytes)
            name("ballastBytes"); num(ballastBytes)
            name("memoryClassMiB"); num(memoryClassMiB)
            name("largeMemoryClassMiB"); num(largeMemoryClassMiB)
            name("scenario"); str(scenario)
            name("shape"); str(shape)
            name("chapters"); num(chapters)
            name("seed"); num(seed)
            name("run"); num(run)
            name("admitted"); bool(admitted)
            name("outcome"); str(outcome)
            name("passed"); bool(passed)
            name("reason"); str(reason)
            name("timings"); obj { for ((measure, millis) in timings) { name(measure); num(millis) } }
            if (sqliteProfile != null) {
                name("sqliteProfile"); obj {
                    if (passed && admitted) profile(sqliteProfile)
                }
            }
            name("memory"); obj {
                for ((measure, peak) in memory) {
                    name(measure); obj {
                        name("javaPeak"); num(peak.javaBytes)
                        name("nativePeak"); num(peak.nativeBytes)
                        name("pssOrRssPeak"); num(peak.pssOrRssBytes)
                        name("ballastBytes"); num(peak.ballastBytes)
                    }
                }
            }
            name("disk"); obj {
                name("db"); num(disk.db)
                name("journal"); num(disk.journal)
                name("wal"); num(disk.wal)
                name("staging"); num(disk.staging)
                name("dbPlusJournal"); num(disk.dbPlusJournal)
            }
            name("initialDbBytes"); num(initialDbBytes)
            name("freeBytesDb"); num(freeBytesDb)
            name("freeBytesStaging"); num(freeBytesStaging)
            name("diskGate"); obj {
                name("freeBytes"); num(diskGate.freeBytes)
                name("neededBytes"); num(diskGate.neededBytes)
                name("passed"); bool(diskGate.passed)
            }
            name("restoreUsage"); arr {
                for (row in restoreUsage) obj {
                    name("phase"); str(row.phase)
                    name("atMillis"); num(row.atMillis)
                    name("physicalBytes"); num(row.physicalBytes)
                    name("inflatedBytes"); num(row.inflatedBytes)
                    name("records"); num(row.records)
                    name("titles"); num(row.titles)
                    name("chapters"); num(row.chapters)
                    name("history"); num(row.history)
                    name("assignments"); num(row.assignments)
                    name("categories"); num(row.categories)
                    name("sources"); num(row.sources)
                    name("searches"); num(row.searches)
                    name("maxChapters"); num(row.maxChapters)
                    name("residentTitles"); num(row.residentTitles)
                    name("residentChapters"); num(row.residentChapters)
                    name("residentCategories"); num(row.residentCategories)
                    name("residentHistory"); num(row.residentHistory)
                    name("projectedCharacters"); num(row.projectedCharacters)
                    name("largestTitleCharacters"); num(row.largestTitleCharacters)
                }
            }
            name("mergeUsage"); arr {
                for (row in mergeUsage) obj {
                    name("phase"); str(row.phase)
                    name("atMillis"); num(row.atMillis)
                    name("effects"); num(row.effects)
                    name("titles"); num(row.titles)
                    name("chapters"); num(row.chapters)
                    name("residentChapters"); num(row.residentChapters)
                    name("maxQueries"); num(row.maxQueries)
                    name("maxRows"); num(row.maxRows)
                    name("maxTextBytes"); num(row.maxTextBytes)
                    name("maxTitleBytes"); num(row.maxTitleBytes)
                    name("maxKeptBytes"); num(row.maxKeptBytes)
                }
            }
            name("expected"); counts(expected)
            name("found"); counts(found)
            name("checks"); obj { for ((check, holds) in checks) { name(check); bool(holds) } }
        }
    }.line()

    private fun JsonLine.profile(profile: SqliteProfile) {
        name("writeCacheBytes"); num(profile.write.maxBytes)
        name("writeSamples"); num(profile.write.count)
        name("listingCacheBytes"); num(profile.listing.maxBytes)
        name("listingSamples"); num(profile.listing.count)
        name("beginNanos"); num(profile.beginNanos)
        name("commitNanos"); num(profile.commitNanos)
        name("otherNanos"); num(profile.otherNanos)
        name("statements"); obj {
            for ((group, times) in profile.statements) {
                name(group); obj {
                    name("prepares"); num(times.prepares)
                    name("steps"); num(times.steps)
                    name("prepareNanos"); num(times.prepareNanos)
                    name("stepNanos"); num(times.stepNanos)
                }
            }
        }
    }

    private fun JsonLine.counts(counts: ExpectedCounts) = obj {
        name("titles"); num(counts.titles)
        name("chapters"); num(counts.chapters)
        name("history"); num(counts.history)
        name("categories"); num(counts.categories)
        name("assignments"); num(counts.assignments)
        name("searches"); num(counts.searches)
        name("localChapters"); num(counts.localChapters)
    }

    companion object {
        const val PLATFORM_DESKTOP = "desktop"
        const val PLATFORM_ANDROID = "android"
        const val OUTCOME_IMPORTED = "imported"
        const val OUTCOME_MERGED = "merged"
        const val OUTCOME_NOT_APPLIED = "notApplied"
        const val OUTCOME_REFUSED = "refused"
        const val OUTCOME_REFUSED_BY_PREVIEW_LIMITS = "refusedByPreviewLimits"
        const val OUTCOME_OUT_OF_MEMORY = "outOfMemory"
        const val OUTCOME_FAILED = "failed"
        const val OUTCOME_TIMED_OUT = "timedOut"

        private const val RESERVE_BYTES = 32L * 1024 * 1024
    }
}

/**
 * Builds one JSON object. A name writes its key and lets the value that follows it write itself, so no
 * value ever adds a comma of its own before its key.
 */
private class JsonLine {

    private val out = StringBuilder()
    private val open = ArrayDeque<Boolean>()
    private var named = false

    fun line(): String = out.toString()

    fun obj(body: JsonLine.() -> Unit) {
        separate()
        out.append('{')
        open.addLast(true)
        body()
        out.append('}')
        open.removeLast()
    }

    fun arr(body: JsonLine.() -> Unit) {
        separate()
        out.append('[')
        open.addLast(true)
        body()
        out.append(']')
        open.removeLast()
    }

    fun name(name: String) {
        separate()
        out.append('"').append(name.escaped()).append("\":")
        named = true
    }

    fun num(value: Long) {
        separate()
        out.append(value)
    }

    fun num(value: Int) = num(value.toLong())

    fun num(value: Long?) {
        separate()
        if (value == null) out.append("null") else out.append(value)
    }

    fun bool(value: Boolean) {
        separate()
        out.append(value)
    }

    fun str(value: String?) {
        separate()
        if (value == null) out.append("null") else out.append('"').append(value.escaped()).append('"')
    }

    /** The comma between two values of one object or array, but never before a value that follows its name. */
    private fun separate() {
        if (named) {
            named = false
            return
        }
        if (open.isEmpty()) return
        if (!open.last()) out.append(',')
        open[open.lastIndex] = false
    }

    private fun String.escaped(): String = buildString {
        for (letter in this@escaped) {
            when {
                letter == '"' -> append("\\\"")
                letter == '\\' -> append("\\\\")
                letter < ' ' -> append("\\u").append(letter.code.toString(16).padStart(4, '0'))
                else -> append(letter)
            }
        }
    }
}
