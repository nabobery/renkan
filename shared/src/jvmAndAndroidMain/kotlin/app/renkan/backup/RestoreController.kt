package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.LocalLibrary
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.MergeStaleException
import app.renkan.library.storage.MergeTooLargeException
import kotlin.time.Clock
import kotlin.time.Instant
import app.renkan.reader.ResourceBudget
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Application lifetime. One destination, one staged file, and at most one unresolved write. */
@OptIn(DelicateCoroutinesApi::class)
internal class RestoreController(
    private val library: LibraryController,
    directory: Path,
    available: Long,
    private val scope: CoroutineScope,
    private val capacity: RestoreCapacity,
    private val afterAdmission: () -> Unit = {},
    private val afterConfirmation: suspend () -> Unit = {},
    private val ids: () -> Pair<ImportAttemptId, ImportCollectionId> = { ImportAttemptId.random() to ImportCollectionId.random() },
    private val merge: MergePolicy? = null,
    private val map: suspend (BackupContents, BackupPreview, BackupLimits) -> FreshRestore = ::freshRestoreOf,
) {
    private val shares = BackupShares.within(available, merging = merge != null)
    private val limits = shares.preview
    private val target = RestoreTarget(Paths.get(library.databasePath), directory)
    private val staging = ArchiveStaging(directory, limits.backup.maxCompressedBytes)
    /** What a preview and a fresh restore reserve, and what other work on the same heap shares with them. */
    internal val previewMemory = ResourceBudget(maxOf(shares.previewBytes, 1))
    private val mergeMemory = ResourceBudget(maxOf(shares.mergeBytes, 1))
    private val lock = Any()
    private var ended = false
    private var result = 0
    private var session: Session? = null
    private var pending: ReviewedImport? = null

    /** Why the library turned down the merge of [pending], which holds while no receipt of it is found. */
    private var refusal: MergeRefusal? = null
    private val mutableStatus = MutableStateFlow<RestoreStatus>(RestoreStatus.Loading)
    val status = mutableStatus.asStateFlow()
    private val mutableOutcome = MutableStateFlow(RestoreOutcome())

    /** [status] together with the last import the library is known to have a receipt of, so that the two always agree. */
    val outcome = mutableOutcome.asStateFlow()
    private var recovery: Job? = null

    /** Only the running [Work] uses it, and each waits for the one before. */
    private var directory: CollectionDirectory? = null

    /** The last number given to a merge session or comparison, so that another file never shows one again. Guarded by [lock]. */
    private var mergeToken = 0L

    private inner class Work(val job: Job) : PreviewWork {
        override suspend fun end() {
            val cancel = synchronized(lock) {
                if (work === this) session?.let(::detach) else null
            }
            cancel?.cancel()
            job.join()
        }
    }

    @Volatile private var work = Work(scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
        runCatching { staging.clear() }
    })

    /** Shows [status] and keeps the last receipt in [outcome] as it is. */
    private fun showStatus(status: RestoreStatus) {
        mutableOutcome.update { it.copy(status = status) }
        mutableStatus.value = status
    }

    /** Under [lock]. Keeps the last receipt in [outcome] with every receipt that is read. */
    private fun settle(result: RestoreStatus) {
        mutableOutcome.update { RestoreOutcome(result, if (result is RestoreStatus.Imported) result else it.last) }
        mutableStatus.value = result
    }

    init {
        library.bindRestores()
        recover()
    }

    /** What the preview, its leases and a fresh restore hold now. */
    internal val previewReservedBytes: Long get() = previewMemory.inUse

    /** What the comparisons and the reviewed plan of a merge hold now, which is 0 while no merge is offered. */
    internal val mergeReservedBytes: Long get() = mergeMemory.inUse

    /** The most the comparisons and the reviewed plan of a merge have held at once. */
    internal val mergeReservedPeakBytes: Long get() = mergeMemory.peak

    internal val reservedBytes: Long get() = previewReservedBytes + mergeReservedBytes

    fun current(): PreviewWork = work

    suspend fun end() {
        val (cancel, jobs) = synchronized(lock) {
            ended = true
            val jobs = listOfNotNull(work.job, recovery)
            session?.let(::detach) to jobs
        }
        cancel?.cancel()
        jobs.forEach { it.join() }
    }

    private fun recover() {
        synchronized(lock) {
            if (ended || recovery?.isActive == true || status.value !in listOf(RestoreStatus.Loading, RestoreStatus.Unknown)) return
            val prior = pending
            val refused = refusal
            val busy = if (prior == null) RestoreStatus.Loading else RestoreStatus.Finishing
            showStatus(busy)
            recovery = scope.launch(Dispatchers.IO) {
                val recovered = try {
                    library.openDatabase().recover(prior).unlessRefused(refused)
                } catch (_: Exception) {
                    ensureActive()
                    if (prior == null) RestoreStatus.Unavailable else RestoreStatus.Unknown
                }
                try {
                    if (prior != null && recovered != RestoreStatus.Unknown) library.showStored(null)
                } finally {
                    synchronized(lock) {
                        if (prior === pending && status.value == busy) {
                            if (recovered != RestoreStatus.Unknown) {
                                pending = null
                                refusal = null
                            }
                            recovery = null
                            settle(recovered)
                        }
                    }
                }
            }
        }
    }

    private data class Request(
        val selection: PreviewSelection = PreviewSelection(DefaultGroups),
        val revision: Long = 0,
        val review: Review? = null,
        val pageRequest: Any = Any(),
    )

    private class Review(val version: Long)

    private class Confirmation(
        val binding: RestoreBinding,
        val reviewedImport: ReviewedImport,
        val version: Long,
        val revision: Long,
    )

    private inner class Session(val window: Window, val id: Int) {
        val answer = CompletableDeferred<AndroidBackupApp>()
        val requests = MutableStateFlow(Request())
        val accepted = CompletableDeferred<BackupState.Shown>()
        var reviewed: Confirmation? = null
        var recorded: RestoreStatus? = null
        var finishing = false
        var version = -1L
        var merge: MergeRun? = null

        /** Why the library turned down what this session confirmed. */
        var refusal: MergeRefusal? = null

        fun publish(frame: RestoreFrame) = synchronized(lock) {
            if (session === this && !window.disposed) window.display(frame)
        }
    }

    fun openWindow(files: RestorePicker): RestoreWindow = Window(files)

    private inner class Window(val files: RestorePicker) : RestoreWindow {
        val view = MutableStateFlow(RestoreFrame())
        private val preview = MutableStateFlow<BackupState>(BackupState.Idle())
        override val frame = view.asStateFlow()
        override val state = preview.asStateFlow()
        override val status = this@RestoreController.status
        override val outcome = this@RestoreController.outcome
        @Volatile private var attachment = Any()

        override fun detachView(replaced: Boolean) {
            val cancel = synchronized(lock) {
                attachment = Any()
                val active = session
                if (replaced && active?.window === this && !active.finishing) detach(active) else {
                    val old = view.value
                    display(RestoreFrame(old.state, old.step, old.revision, old.canReview, old.consent, old.listingVersion, old.merge))
                    null
                }
            }
            cancel?.cancel()
        }
        @Volatile var chosen: PreviewWork = PreviewWork {}
        var disposed = false

        fun display(next: RestoreFrame) {
            view.value = next
            preview.value = view.value.state
        }

        override fun belongsTo(library: LocalLibrary?) = library === this@RestoreController.library
        override fun choose() = actions(frame.value).choose()
        override fun readAs(app: AndroidBackupApp) = actions(frame.value).readAs(app)
        override fun showPage(index: Int) = actions(frame.value).showPage(index)
        override fun select(result: Int, group: PreviewGroup, selected: Boolean) = actions(frame.value).select(result, group, selected)
        override fun close() = actions(frame.value).close()
        override fun current() = chosen
        override fun checkAgain() = recover()

        override fun dispose() {
            val cancel = synchronized(lock) {
                disposed = true
                val active = session
                if (active?.window === this) detach(active) else {
                    display(RestoreFrame())
                    null
                }
            }
            cancel?.cancel()
        }

        override fun visit(): RestoreVisit = Visit()

        private inner class Visit : RestoreVisit {
            private val attached = attachment
            private var left = false

            fun current() = !left && attached === attachment && !disposed && !ended

            override fun actions(displayed: RestoreFrame) = actionsFor(displayed, this)

            override fun leave() = synchronized(lock) { left = true }

            override fun back(displayed: RestoreFrame): RestoreDeparture? {
                val (cancel, cleanup) = synchronized(lock) {
                    if (!current() || view.value !== displayed) return null
                    left = true
                    val active = session?.takeIf { it.window === this@Window }
                    if (active?.finishing == true) return RestoreDeparture(null)
                    active?.let(::detach) to (chosen as? Work)?.takeUnless { it.job.isCompleted }
                }
                cancel?.cancel()
                return RestoreDeparture(cleanup)
            }

            override fun checkAgain() {
                synchronized(lock) {
                    if (current() && status.value == RestoreStatus.Unknown) recover()
                }
            }

            override fun refresh(version: Long) {
                synchronized(lock) {
                    val rows = library.state.value
                    if (!current() || status.value == RestoreStatus.Finishing || rows.listingVersion != version ||
                        rows.categoriesCurrent || !rows.loaded || !rows.writable
                    ) return
                }
                library.retryListing()
            }
        }

        override fun actions(displayed: RestoreFrame) = actionsFor(displayed, Visit())

        private fun actionsFor(displayed: RestoreFrame, visit: Visit): RestoreActions = object : RestoreActions, BackupPreviews by this {
            private val issued = view.value === displayed

            private fun owned(change: (Session) -> Unit) {
                synchronized(lock) {
                    val s = session ?: return
                    if (issued && visit.current() && !s.finishing && view.value === displayed && s.window === this@Window) change(s)
                }
            }

            override fun choose() = chooseFile(this@Window, displayed) { issued && visit.current() }
            override fun close() {
                var cancel: Job? = null
                owned { cancel = detach(it) }
                cancel?.cancel()
            }
            override fun readAs(app: AndroidBackupApp) = owned { s ->
                val asked = displayed.state as? BackupState.AppNeeded ?: return@owned
                if (app in asked.choices) s.answer.complete(app)
            }

            override val merge: MergeActions = object : MergeActions {
                private fun run(change: MergeRun.(MergeFrame) -> MergeFrame?) = owned { s ->
                    val run = s.merge ?: return@owned
                    val rows = library.state.value
                    if (displayed.listingVersion != rows.listingVersion || !rows.loaded || !rows.categoriesCurrent) return@owned
                    val next = run.change(displayed.merge ?: return@owned) ?: return@owned
                    display(RestoreFrame(BackupState.Merging, revision = next.choices.revision, listingVersion = displayed.listingVersion, merge = next))
                }

                override fun answer(answers: MergeAnswers) = run { answer(it, answers) }
                override fun showCollections(page: Int) = run { showCollections(it, page) }
                override fun lookFurther() = run { lookFurther(it) }
                override fun compare() = run { compare(it) }
                override fun reconsider() = run { reconsider() }
                override fun change(edit: MergeEdit) = run { change(it, edit) }
                override fun showTitles(page: Int) = run { showTitles(it, page) }
                override fun showCategories(page: Int) = run { showCategories(it, page) }
                override fun showChapters(title: Int?, page: Int) = run { showChapters(it, title, page) }
                override fun review() = run { review(it) }
                override fun confirm() = run { confirm(it) }
                override fun withdraw() = run { withdraw() }
            }

            override fun select(result: Int, group: PreviewGroup, selected: Boolean) = owned { s ->
                if (s.id != result || s.accepted.isCompleted || group !in SupportedGroups || displayed.state !is BackupState.Shown) return@owned
                val old = s.requests.value
                val groups = old.selection.groups
                if ((group in groups) == selected) return@owned
                s.reviewed = null
                val next = if (selected) groups + group else groups - group
                s.requests.value = Request(old.selection.copy(groups = next), old.revision + 1)
                display(RestoreFrame(displayed.state, RestoreStep.Checking, old.revision + 1, listingVersion = s.version))
            }

            override fun showPage(index: Int) = owned { s ->
                if (displayed.state is BackupState.Shown && !s.accepted.isCompleted) {
                    val old = s.requests.value
                    s.requests.value = old.copy(selection = old.selection.copy(page = index), pageRequest = Any())
                }
            }

            override fun review() = owned { s ->
                if (displayed.canReview && currentListing(s.version) && !s.accepted.isCompleted) {
                    s.requests.value = s.requests.value.copy(review = Review(s.version))
                    display(RestoreFrame(displayed.state, RestoreStep.Checking, displayed.revision, listingVersion = s.version))
                }
            }

            override fun confirm() {
                synchronized(lock) {
                    val s = session ?: return
                    val reviewed = s.reviewed ?: return
                    val live = view.value
                    if (!issued || !visit.current() || s.window !== this@Window || s.finishing || displayed.consent == null ||
                        displayed.consent !== live.consent || live.step != RestoreStep.Confirm ||
                        live.state !== reviewed.binding.shown || !currentListing(reviewed.version) ||
                        s.requests.value.revision != reviewed.revision || !canStart()
                    ) return
                    if (s.accepted.complete(reviewed.binding.shown)) {
                        display(RestoreFrame(live.state, RestoreStep.Preparing, reviewed.revision, listingVersion = s.version))
                    }
                }
            }
        }
    }

    private fun canStart() = status.value == RestoreStatus.Empty || status.value == RestoreStatus.NotApplied

    private fun currentListing(version: Long): Boolean = library.state.value.run {
        listingVersion == version && categoriesCurrent && loaded && canStartAction
    }

    /** Under lock. Cancel the captured job after unlocking, since provider handlers may run inline. */
    private fun detach(s: Session): Job? {
        val cancel = if (s.finishing) null else work.job
        if (!s.finishing) session = null
        s.window.display(RestoreFrame())
        return cancel
    }

    private fun chooseFile(window: Window, expected: RestoreFrame, current: () -> Boolean) {
        val start = CompletableDeferred<Unit>()
        val previous = synchronized(lock) {
            if (!current() || window.frame.value !== expected || session?.finishing == true ||
                status.value == RestoreStatus.Unknown || pending != null
            ) return
            val earlier = work
            val prior = session
            val next = Session(window, ++result)
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                withContext(NonCancellable) {
                    start.await()
                    earlier.job.join()
                }
                ensureActive()
                if (synchronized(lock) { session === next && !ended && !window.disposed && isActive }) runChoice(next)
            }
            session = next
            work = Work(job)
            window.chosen = work
            if (prior?.window !== window) prior?.window?.display(RestoreFrame())
            next.publish(RestoreFrame(BackupState.Working(PreviewStep.Choosing)))
            earlier
        }
        try {
            afterAdmission()
            previous.job.cancel()
        } finally {
            start.complete(Unit)
        }
    }

    private suspend fun pick(s: Session): PickedBackup? {
        val context = currentCoroutineContext()
        var claimed = false
        var returned = false
        fun current() = session === s && !ended && !s.window.disposed && context.isActive
        val result = try {
            s.window.files.pick {
                synchronized(lock) {
                    if (returned || claimed || !current()) false else {
                        claimed = true
                        true
                    }
                }
            }
        } finally {
            synchronized(lock) { returned = true }
        }
        return synchronized(lock) { result.takeIf { claimed && current() } }
    }

    private suspend fun runChoice(s: Session) {
        var outcome: RestoreStatus? = null
        var read: RestoreStatus? = null
        val problem = try {
            pick(s)?.let { picked ->
                val leases = RestoreLeases(previewMemory, limits.reservedBytes)
                val gate = library.RestoreListing()
                try {
                    outcome = process(s, picked, leases, gate)
                } finally {
                    try {
                        synchronized(lock) {
                            s.reviewed = null
                            s.merge = null
                        }
                        leases.release()
                    } finally {
                        // Closing the library waits for a merge's claim, so its result is read before that ends.
                        try {
                            if (s.finishing) read = withContext(NonCancellable) { resolve(s, outcome) }
                        } finally {
                            gate.release()
                        }
                    }
                }
            }
            null
        } catch (failure: PreviewRefusal) {
            failure.problem
        } catch (_: ChapterContainerException) {
            PreviewProblem.TooLarge
        } catch (_: Exception) {
            if (!s.finishing) currentCoroutineContext().ensureActive()
            PreviewProblem.Unavailable
        }
        withContext(NonCancellable) {
            if (s.finishing) {
                val resolved = read ?: resolve(s, outcome)
                try {
                    library.showStored(null)
                } finally {
                    synchronized(lock) {
                        session = null
                        s.window.display(RestoreFrame())
                        if (resolved == RestoreStatus.Unknown) refusal = s.refusal else pending = null
                        settle(resolved)
                    }
                }
            } else synchronized(lock) {
                if (session === s) {
                    session = null
                    val step = if (problem != null) RestoreStep.Refused else RestoreStep.Preview
                    s.window.display(RestoreFrame(BackupState.Idle(problem), step))
                }
            }
        }
    }

    /** What a session that started writing ended with: its own result, or what its receipt says when that is lost. */
    private suspend fun resolve(s: Session, outcome: RestoreStatus?): RestoreStatus = outcome ?: s.recorded ?: try {
        library.openDatabase().recover(checkNotNull(pending)).unlessRefused(s.refusal)
    } catch (_: Exception) {
        RestoreStatus.Unknown
    }

    private suspend fun requireSpace(usage: RestoreUsage): RestoreSpace {
        val state = library.state.value
        if (!state.loaded || !state.categoriesCurrent) throw PreviewRefusal(PreviewProblem.Unavailable)
        val space = capacity.admit(target, usage.beside(state))
        currentCoroutineContext().ensureActive()
        if (space == null) throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
        val latest = library.state.value
        if (state.listingVersion != latest.listingVersion || state.unlisted !== latest.unlisted) {
            val reviewed = usage.phase == RestorePhase.Prepare || usage.phase == RestorePhase.Commit
            if (reviewed && latest.loaded && latest.categoriesCurrent) throw PreviewRefusal(PreviewProblem.LibraryChanged)
            throw PreviewRefusal(PreviewProblem.Unavailable)
        }
        return space
    }

    private suspend fun process(
        s: Session,
        picked: PickedBackup,
        leases: RestoreLeases,
        gate: LibraryController.RestoreListing,
    ): RestoreStatus? {
        s.publish(RestoreFrame(BackupState.Working(PreviewStep.Copying)))
        val file = picked.stage(staging, previewDecode(limits.backup), limits.backup, { s.publish(RestoreFrame(it)) }, s.answer::await) {
            leases.checkPreview(requireSpace(it))
        }
        if (merge != null && mergeInto(s, file, leases, merge, gate)) return s.recorded
        val confirmation = awaitConfirmation(s, file, leases)
        afterConfirmation()
        val db = library.openDatabase()
        val reviewed = confirmation.reviewedImport
        val existing = s.recorded ?: reviewed.check(db)
        if (existing == RestoreStatus.NotApplied) {
            val current = library.state.value.run { loaded && categoriesCurrent }
            throw PreviewRefusal(if (current) PreviewProblem.LibraryChanged else PreviewProblem.Unavailable)
        }
        if (existing != null) {
            synchronized(lock) {
                if (!s.finishing && (session !== s || !canStart())) return null
                pending = reviewed
                s.finishing = true
            }
            return withContext(NonCancellable) {
                showStatus(RestoreStatus.Finishing)
                s.publish(RestoreFrame())
                gate.invalidate()
                existing
            }
        }
        val issued = confirmation.binding
        val shown = s.accepted.await()
        val usage = checkNotNull(file.usage).copy(
            phase = RestorePhase.Prepare,
            selectedSearches = shown.preview.groups.single { it.group == PreviewGroup.SavedSearches }.count.included,
        )
        leases.prepare(requireSpace(usage))
        fun valid() = session === s && !ended && s.reviewed === confirmation &&
            currentListing(confirmation.version) && canStart() &&
            issued.accepts(file.contents, shown, s.id, s.requests.value.revision)
        fun refusal() = when {
            gate.refusedForReaders -> PreviewProblem.ReadersOpen
            library.state.value.run { loaded && categoriesCurrent && listingVersion != confirmation.version } -> PreviewProblem.LibraryChanged
            else -> PreviewProblem.Unavailable
        }
        currentCoroutineContext().ensureActive()
        if (!synchronized(lock) { valid() }) throw PreviewRefusal(refusal())
        val rows = issued.prepare(file.contents, shown, s.id, s.requests.value.revision, map)
        check(rows.counts == reviewed.counts)
        val context = currentCoroutineContext()
        val applied = gate.write(
            confirmation.version,
            probe = {
                val finalSpace = requireSpace(usage.copy(phase = RestorePhase.Commit))
                if (!leases.covers(finalSpace)) throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
            },
            promote = {
                synchronized(lock) {
                    if (!context.isActive || !valid()) false else {
                        pending = reviewed
                        s.finishing = true
                        true
                    }
                }
            },
        ) {
            showStatus(RestoreStatus.Finishing)
            s.publish(RestoreFrame())
            reviewed.apply(db, rows)
        }
        return applied ?: throw PreviewRefusal(refusal())
    }

    /**
     * Returns false at once when the library is empty. Otherwise it stays until the file is closed, or returns true once
     * what was confirmed is written, and then [Session.recorded] has the result unless it has to be read again.
     */
    private suspend fun mergeInto(s: Session, file: StagedBackup, leases: RestoreLeases, policy: MergePolicy, gate: LibraryController.RestoreListing): Boolean {
        val db = library.openDatabase()
        if (db.read { it.imports.isFresh() }) return false
        val known = directory ?: CollectionDirectory(db).also { directory = it }
        fun publish(merge: MergeFrame?, version: Long?) {
            val state = if (merge == null) BackupState.Working(PreviewStep.Reading) else BackupState.Merging
            s.publish(RestoreFrame(state, revision = merge?.choices?.revision ?: 0, listingVersion = version, merge = merge))
        }
        val run = MergeRun(
            file, policy, target, mergeMemory, library, db, known, lock, { leases.checkPreview(requireSpace(checkNotNull(file.usage))) }, ::publish, ids, { ++mergeToken },
        ) { merge, version, probe, wanted -> write(s, db, gate, merge, version, probe, wanted) }
        synchronized(lock) { s.merge = run }
        run.run()
        return true
    }

    private fun mayMerge() = when (status.value) {
        RestoreStatus.Empty, RestoreStatus.NotApplied, is RestoreStatus.Imported, is RestoreStatus.NotMerged -> true
        else -> false
    }

    /**
     * Writes [merge] unless the library holds a receipt of it already, and once [wanted] agrees while nothing waits. What
     * is promised is finished whatever happens to the caller, and only [Session.recorded] or the receipt tells.
     */
    private suspend fun write(
        s: Session,
        db: LibraryDatabase,
        gate: LibraryController.RestoreListing,
        merge: ReviewedMerge,
        version: Long,
        probe: suspend () -> Unit,
        wanted: () -> Boolean,
    ): MergeProblem? {
        val known = ReviewedImport(merge.attempt, merge.counts)
        val context = currentCoroutineContext()
        var refused: MergeProblem = MergeProblem.LibraryBusy
        fun promote(): Boolean = synchronized(lock) {
            if (!context.isActive || session !== s || ended || s.finishing) return false
            if (!mayMerge()) {
                refused = MergeProblem.Unavailable
                return false
            }
            wanted().also { promoted ->
                if (promoted) {
                    pending = known
                    s.finishing = true
                }
            }
        }
        val stored = db.read { it.imports.receipt(known.attempt.id) }
        try {
            if (stored != null) {
                gate.write(version, probe = {}, ::promote) {
                    s.recorded = known.result(stored)
                    showStatus(RestoreStatus.Finishing)
                    s.publish(RestoreFrame())
                }
            } else gate.claim(version, probe, ::promote) {
                showStatus(RestoreStatus.Finishing)
                s.publish(RestoreFrame())
                s.recorded = try {
                    known.result(db.writeMerge(merge, Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())))
                } catch (_: MergeStaleException) {
                    s.refusal = MergeRefusal.Stale
                    null
                } catch (_: MergeTooLargeException) {
                    s.refusal = MergeRefusal.TooLarge
                    null
                } catch (_: Exception) {
                    null
                }
            }
        } finally {
            if (!s.finishing) gate.release()
        }
        return when {
            s.finishing -> null
            gate.refusedForReaders -> MergeProblem.ReadersOpen
            else -> refused
        }
    }

    private suspend fun awaitConfirmation(s: Session, file: StagedBackup, leases: RestoreLeases): Confirmation = coroutineScope {
        val count = launch {
            val listings = library.state.map { ListingStamp(it.listingVersion, it.loaded && it.canStartAction && it.categoriesCurrent) }.distinctUntilChanged()
            combine(s.requests, listings, status) { request, stamp, result -> Triple(request, stamp, result) }
                .collectLatest { (request, stamp, result) ->
                    val state = library.state.value
                    if (state.listingVersion != stamp.version) return@collectLatest
                    val old = synchronized(lock) {
                        if (session !== s || s.accepted.isCompleted || s.requests.value !== request) return@collectLatest
                        if (s.version != stamp.version || !stamp.current) {
                            s.reviewed = null
                            s.publish(RestoreFrame(BackupState.Working(PreviewStep.Reading)))
                        }
                        s.reviewed
                    }
                    leases.checkPreview(requireSpace(checkNotNull(file.usage)))
                    val binding = RestoreBinding.issue(file.contents, s.id, request.selection, request.revision, state.currentCategories)
                    val preview = binding.shown.preview
                    val eligible = preview.hasFreshContent && (preview.evidence.isSizeKnown || preview.evidence.encoding == BackupEncoding.VerifiedGzip) &&
                        stamp.current && canStart()
                    var confirmed = old?.let {
                        check(preview.importGroups() == it.reviewedImport.attempt.groups && preview.importCounts() == it.reviewedImport.counts)
                        Confirmation(binding, it.reviewedImport, stamp.version, request.revision)
                    }
                    var refused = false
                    if (eligible && request.review?.version == stamp.version && old == null && s.version == stamp.version) {
                        val candidate = ReviewedImport(file, preview, ids())
                        val known = candidate.check(library.openDatabase())
                        when (known) {
                            null -> confirmed = Confirmation(binding, candidate, stamp.version, request.revision)
                            RestoreStatus.NotApplied -> refused = true
                            else -> {
                                synchronized(lock) {
                                    if (session !== s || s.requests.value !== request || !currentListing(stamp.version) || !canStart()) {
                                        return@collectLatest
                                    }
                                    s.reviewed = Confirmation(binding, candidate, stamp.version, request.revision)
                                    s.recorded = known
                                    pending = candidate
                                    s.finishing = true
                                }
                                showStatus(RestoreStatus.Finishing)
                                s.accepted.complete(binding.shown)
                                return@collectLatest
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        if (session !== s || s.accepted.isCompleted || s.requests.value !== request || result !== status.value ||
                            library.state.value.listingVersion != stamp.version || stamp.current != currentListing(stamp.version)
                        ) return@synchronized
                        s.version = stamp.version
                        s.reviewed = confirmed
                        val step = when {
                            refused -> RestoreStep.Refused
                            confirmed != null -> RestoreStep.Confirm
                            else -> RestoreStep.Preview
                        }
                        s.publish(RestoreFrame(
                            binding.shown, step, request.revision,
                            canReview = eligible && confirmed == null && !refused,
                            consent = if (confirmed == null) null else request.review,
                            listingVersion = stamp.version,
                        ))
                    }
                }
        }
        s.accepted.await()
        count.cancelAndJoin()
        checkNotNull(s.reviewed)
    }

    private data class ListingStamp(val version: Long, val current: Boolean)
}
