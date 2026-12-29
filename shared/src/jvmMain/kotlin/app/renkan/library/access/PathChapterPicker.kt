package app.renkan.library.access

import java.nio.file.Path
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlinx.coroutines.asExecutor

/**
 * The chapter picker of dialogs that choose a path. What was chosen is described as a dropped path is,
 * through [lookUpPath]: off the dialog's thread, on [PATH_LOOKUPS], and within [lookupTimeout], so a
 * drive or share that stopped answering ends the pick with an [java.io.IOException] that says why
 * instead of holding its action. [chooseArchive] and [chooseFolder] show their dialog and return what
 * was chosen, or null when it was closed.
 */
class PathChapterPicker internal constructor(
    private val chooseArchive: suspend () -> Path?,
    private val chooseFolder: suspend () -> Path?,
    private val describePath: (Path) -> LocalDocument,
    private val lookupTimeout: Duration,
    private val lookups: Executor,
) : ChapterPicker {
    constructor(chooseArchive: suspend () -> Path?, chooseFolder: suspend () -> Path?) :
        this(chooseArchive, chooseFolder, PathDocuments::describe, PATH_LOOKUP_TIMEOUT, PATH_LOOKUPS.asExecutor())

    override suspend fun pickArchive(): LocalDocument? = chooseArchive()?.let { describe(it) }

    override suspend fun pickFolder(): LocalDocument? = chooseFolder()?.let { describe(it) }

    private suspend fun describe(path: Path): LocalDocument = lookUpPath(path, lookupTimeout, lookups) { describePath(path) }
}
