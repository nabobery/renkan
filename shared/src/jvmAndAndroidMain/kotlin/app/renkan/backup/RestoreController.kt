package app.renkan.backup

import app.renkan.library.LibraryController
import app.renkan.library.LocalLibrary
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.index.ChapterContainerException
import app.renkan.library.storage.FreshRestore
import app.renkan.library.storage.ImportAttemptId
import app.renkan.library.storage.ImportCollectionId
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Claim once on the picker dispatcher immediately before launching. A refused handoff must do nothing. */
internal fun interface PickerEntry {
    fun claim(): Boolean
}

/** An adapter must carry [PickerEntry] through any queue and discard results from a refused launch. */
internal fun interface RestorePicker {
    suspend fun pick(entry: PickerEntry): PickedBackup?
}

/** Application lifetime. One destination, one staged file, and at most one unresolved write. */
@OptIn(DelicateCoroutinesApi::class)
internal class RestoreController(
    private val library: LibraryController,
    directory: Path,
    available: Long,
    private val scope: CoroutineScope,
    private val capacity: RestoreCapacity,
    private val afterAdmission: () -> Unit = {},
    private val ids: () -> Pair<ImportAttemptId, ImportCollectionId> = { ImportAttemptId.random() to ImportCollectionId.random() },
    private val merge: MergePolicy? = null,
    private val map: suspend (BackupContents, BackupPreview, BackupLimits) -> FreshRestore = ::freshRestoreOf,
) {
    private val limits = PreviewLimits.within(available)
    private val target = RestoreTarget(Paths.get(library.databasePath), directory)
    private val staging = ArchiveStaging(directory, limits.backup.maxCompressedBytes)
    private val memory = ResourceBudget(maxOf(available, 1))
    private val lock = Any()
    private var ended = false
    private var result = 0
    private var session: Session? = null
    private var pending: ReviewedImport? = null
    private val mutableStatus = MutableStateFlow<RestoreStatus>(RestoreStatus.Loading)
    val status = mutableStatus.asStateFlow()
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

    init {
        library.bindRestores()
        recover()
    }

    internal val reservedBytes: Long get() = memory.inUse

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
            val busy = if (prior == null) RestoreStatus.Loading else RestoreStatus.Finishing
            mutableStatus.value = busy
            recovery = scope.launch(Dispatchers.IO) {
                val recovered = try {
                    library.openDatabase().recover(prior)
                } catch (_: Exception) {
                    ensureActive()
                    if (prior == null) RestoreStatus.Unavailable else RestoreStatus.Unknown
                }
                try {
                    if (prior != null && recovered != RestoreStatus.Unknown) library.showStored(null)
                } finally {
                    synchronized(lock) {
                        if (prior === pending && status.value == busy) {
                            if (recovered != RestoreStatus.Unknown) pending = null
                            recovery = null
                            mutableStatus.value = recovered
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
        val problem = try {
            pick(s)?.let { picked ->
                val leases = RestoreLeases(memory, limits.reservedBytes)
                val gate = library.RestoreListing()
                try {
                    outcome = process(s, picked, leases, gate)
                } finally {
                    try {
                        synchronized(lock) { s.reviewed = null }
                        leases.release()
                    } finally {
                        gate.release()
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
                val attempt = checkNotNull(pending)
                val resolved = outcome ?: try {
                    library.openDatabase().recover(attempt)
                } catch (_: Exception) {
                    RestoreStatus.Unknown
                }
                try {
                    library.showStored(null)
                } finally {
                    synchronized(lock) {
                        session = null
                        s.window.display(RestoreFrame())
                        if (resolved != RestoreStatus.Unknown) pending = null
                        mutableStatus.value = resolved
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

    private suspend fun requireSpace(usage: RestoreUsage): RestoreSpace {
        val state = library.state.value
        if (!state.loaded || !state.categoriesCurrent) throw PreviewRefusal(PreviewProblem.Unavailable)
        val space = capacity.admit(target, usage.beside(state))
        currentCoroutineContext().ensureActive()
        if (space == null) throw PreviewRefusal(PreviewProblem.NotEnoughMemory)
        val latest = library.state.value
        if (state.listingVersion != latest.listingVersion || state.unlisted !== latest.unlisted) {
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
        if (merge != null) mergeInto(s, file, leases, merge)
        val confirmation = awaitConfirmation(s, file, leases)
        val db = library.openDatabase()
        val reviewed = confirmation.reviewedImport
        val existing = s.recorded ?: reviewed.check(db)
        if (existing == RestoreStatus.NotApplied) throw PreviewRefusal(PreviewProblem.Unavailable)
        if (existing != null) {
            synchronized(lock) {
                if (!s.finishing && (session !== s || !canStart())) return null
                pending = reviewed
                s.finishing = true
            }
            return withContext(NonCancellable) {
                mutableStatus.value = RestoreStatus.Finishing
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
        currentCoroutineContext().ensureActive()
        if (!synchronized(lock) { valid() }) throw PreviewRefusal(PreviewProblem.Unavailable)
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
            mutableStatus.value = RestoreStatus.Finishing
            s.publish(RestoreFrame())
            reviewed.apply(db, rows)
        }
        return applied ?: throw PreviewRefusal(PreviewProblem.Unavailable)
    }

    /** Returns at once when the library is empty, and otherwise stays until the file is closed. It never writes. */
    private suspend fun mergeInto(s: Session, file: StagedBackup, leases: RestoreLeases, policy: MergePolicy) {
        val db = library.openDatabase()
        if (db.read { it.imports.isFresh() }) return
        val known = directory ?: CollectionDirectory(db).also { directory = it }
        val run = MergeRun(file, policy, target, memory, library, db, known, lock, { leases.checkPreview(requireSpace(checkNotNull(file.usage))) }, { ++mergeToken }) { merge, version ->
            val state = if (merge == null) BackupState.Working(PreviewStep.Reading) else BackupState.Merging
            s.publish(RestoreFrame(state, revision = merge?.choices?.revision ?: 0, listingVersion = version, merge = merge))
        }
        synchronized(lock) { s.merge = run }
        run.run()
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
                                mutableStatus.value = RestoreStatus.Finishing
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
