package app.renkan.activation

import app.renkan.catalog.HttpCatalogTransport
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryFetcher
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.RefreshProblem
import app.renkan.library.storage.RepositoryId
import app.renkan.library.storage.RepositoryRecord
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Runs a package's code where it can reach nothing of Renkan's. */
fun interface PackageTrial {
    /** Starts [entryClasses] of [file] once. Returning or being cancelled ends whatever still runs of it. */
    suspend fun run(file: Path, entryClasses: List<String>): TrialOutcome
}

/**
 * Keeps the extensions in [files] and their versions in the library's database.
 *
 * Starting settles what an earlier run left behind before anything else: a trial that did not finish
 * counts as failed, a damaged active version gives way to the one before it, and files no version
 * needs are deleted. Local reading does not wait for this.
 *
 * Each package has at most one task. Its trial is recorded before any of its code runs and judged in
 * another transaction afterwards, which checks that the repository still allows it. Turning off or
 * removing a repository stops its tasks. Questions and problems live only as long as this controller.
 *
 * [database] returns the library's one open database. Close this controller before the library.
 */
class ExtensionController internal constructor(
    private val database: suspend () -> LibraryDatabase,
    repositories: Flow<RepositoriesState>,
    private val scope: CoroutineScope,
    private val files: PackageFiles,
    fetcher: RepositoryFetcher,
    inspector: PackageInspector,
    private val trial: PackageTrial,
) : Extensions {

    /**
     * Keeps the package files in [directory], which must be private to the app. [allowLoopbackHttp]
     * accepts plain HTTP to this device, only for builds that replay fixtures.
     */
    constructor(
        database: suspend () -> LibraryDatabase,
        repositories: Flow<RepositoriesState>,
        scope: CoroutineScope,
        directory: Path,
        inspector: PackageInspector,
        trial: PackageTrial,
        allowLoopbackHttp: Boolean = false,
    ) : this(
        database,
        repositories,
        scope,
        PackageFiles(directory, MAX_PACKAGE_BYTES),
        RepositoryFetcher(HttpCatalogTransport(), allowLoopbackHttp = allowLoopbackHttp),
        inspector,
        trial,
    )

    private val mutableState = MutableStateFlow(ExtensionsState())
    override val state: StateFlow<ExtensionsState> = mutableState.asStateFlow()

    private val loader = CandidateLoader(database, fetcher, files, inspector)
    private val work = SupervisorJob(scope.coroutineContext[Job])
    private val downloads = Semaphore(MAX_DOWNLOADS)
    private val trying = Mutex()

    /** Guards what follows, and every change of [state]. Never held while suspending. */
    private val lock = Any()
    private var records = emptyMap<String, ActivationRecord>()
    private var enabled = emptySet<RepositoryId>()
    private var damaged = emptySet<Sha256>()
    private val tasks = HashMap<String, Task>()
    private val asked = HashMap<String, Asked>()
    private val problems = HashMap<String, ExtensionProblem>()
    private var ready = false

    /** Held from reading the versions until showing them, so what is shown never goes back to an earlier read. */
    private val listing = Mutex()

    private class Task(val packageName: String, val repositoryId: RepositoryId?, var step: ExtensionStep) {
        lateinit var job: Job

        /** What its code runs under, from when that is stored until the code ended. */
        var probing: PackageApproval? = null
    }

    /** [question] is about the catalog published as [snapshot]. [checked] is what an approval would try. */
    private class Asked(val question: ExtensionQuestion, val snapshot: Long, val checked: CandidateLoad.Checked? = null)

    /** What there was when a read began. Code ran for [trials] already. */
    private class Before(val tasks: List<Task>, val trials: List<Task>, val asked: Set<Asked>)

    init {
        scope.launch(work) {
            if (!recover()) return@launch
            repositories.map { state -> state.repositories.map { Triple(it.id, it.enabled, it.snapshot) } }.distinctUntilChanged().collect { publish() }
        }
    }

    override fun install(repositoryId: RepositoryId, packageName: String) =
        begin(packageName, repositoryId, ExtensionStep.Downloading) { load(it, repositoryId) }

    override fun answer(packageName: String, question: ExtensionQuestion, allow: Boolean) {
        val answered = synchronized(lock) {
            val current = asked[packageName]
            if (packageName in tasks || current?.question != question) return
            asked -= packageName
            render()
            current
        }
        if (!allow) return
        when (question) {
            is ExtensionQuestion.ContactOrigin -> begin(packageName, question.repositoryId, ExtensionStep.Downloading) { task ->
                database().write {
                    val repository = it.catalog.repository(question.repositoryId)
                    if (repository?.enabled != true || repository.snapshot != answered.snapshot) throw LibraryStaleStateException("The repository changed meanwhile.")
                    it.catalog.approveOrigin(question.repositoryId, question.origin)
                }
                load(task, question.repositoryId)
            }
            is ExtensionQuestion.Approve -> begin(packageName, question.repositoryId, ExtensionStep.Trying) { attempt(it, checkNotNull(answered.checked), question.request) }
        }
    }

    override fun cancel(packageName: String) {
        synchronized(lock) {
            tasks[packageName]?.takeIf { it.step != ExtensionStep.Removing }?.job?.cancel()
            asked -= packageName
            problems -= packageName
            render()
        }
    }

    override fun remove(packageName: String) {
        synchronized(lock) {
            val previous = tasks[packageName]
            if (!ready || previous?.step == ExtensionStep.Removing) return
            previous?.job?.cancel()
            task(packageName, null, ExtensionStep.Removing) {
                withContext(NonCancellable) {
                    previous?.job?.join()
                    database().write { it.activation.remove(packageName) }
                }
            }
        }.start()
    }

    /** Stops every task and waits until none uses the database. Nothing starts afterwards. */
    suspend fun close() {
        synchronized(lock) { ready = false }
        work.cancel()
        work.join()
    }

    /** Returns whether extensions can be used. */
    private suspend fun recover(): Boolean {
        try {
            val db = database()
            val stored = db.read { it.activation.records() }.values.flatMap { it.digests }.toSet()
            val broken = stored.filterTo(HashSet()) { files.find(it) == null }
            val (found, repositories) = db.write { it.activation.recover(broken) to it.catalog.repositories() }
            try {
                files.keepOnly(found.values.flatMapTo(HashSet()) { it.record.digests })
            } catch (_: IOException) {
                // What could not be deleted only takes up space. The next start tries again.
            }
            synchronized(lock) {
                damaged = broken
                for ((packageName, recovery) in found) {
                    val outcome = recovery.outcome
                    if (outcome is RecoveryOutcome.Restored) {
                        problems[packageName] = ExtensionProblem.Restored(outcome.damaged.versionCode)
                    } else if (recovery.interrupted != null) {
                        problems[packageName] = ExtensionProblem.Interrupted(recovery.interrupted.versionCode)
                    }
                }
                ready = true
                show(found.mapValues { it.value.record }, repositories)
            }
            return true
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            synchronized(lock) { mutableState.value = ExtensionsState(loaded = true, available = false) }
            return false
        }
    }

    private fun begin(packageName: String, repositoryId: RepositoryId, step: ExtensionStep, run: suspend (Task) -> Unit) {
        synchronized(lock) {
            if (!ready || packageName in tasks) return
            task(packageName, repositoryId, step, run)
        }.start()
    }

    /** Registers the package's only task, to be started outside [lock]. Called under [lock]. */
    private fun task(packageName: String, repositoryId: RepositoryId?, step: ExtensionStep, run: suspend (Task) -> Unit): Job {
        val task = Task(packageName, repositoryId, step)
        task.job = scope.launch(work, start = CoroutineStart.LAZY) { perform(task, run) }
        tasks[packageName] = task
        asked -= packageName
        problems -= packageName
        render()
        task.job.invokeOnCompletion {
            synchronized(lock) {
                if (tasks[packageName] === task) {
                    tasks -= packageName
                    render()
                }
            }
        }
        return task.job
    }

    private suspend fun perform(task: Task, run: suspend (Task) -> Unit) {
        try {
            run(task)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: LibraryStaleStateException) {
            report(task, ExtensionProblem.NotOffered)
        } catch (_: Exception) {
            report(task, ExtensionProblem.NotSaved)
        } finally {
            // Cancelling can arrive after the commit, so only the database says what was stored.
            withContext(NonCancellable) { publish() }
        }
    }

    private suspend fun load(task: Task, repositoryId: RepositoryId) {
        when (val loaded = downloads.withPermit { loader.load(repositoryId, task.packageName) }) {
            is CandidateLoad.Checked -> when (val verdict = loaded.verdict) {
                is CandidateVerdict.Eligible -> attempt(task, loaded, verdict.approval)
                is CandidateVerdict.NeedsApproval -> {
                    val candidate = loaded.candidate
                    ask(task, Asked(ExtensionQuestion.Approve(repositoryId, candidate.repository.name, candidate.listed, verdict.request, verdict.reasons), loaded.snapshot, loaded))
                }
                is CandidateVerdict.Rejected -> report(task, ExtensionProblem.Rejected(verdict.problems))
            }
            is CandidateLoad.NeedsApproval -> ask(task, Asked(ExtensionQuestion.ContactOrigin(repositoryId, loaded.repositoryName, loaded.use, loaded.origin), loaded.snapshot))
            is CandidateLoad.NotDownloaded -> report(task, ExtensionProblem.NotDownloaded(loaded.problem))
            is CandidateLoad.Unsupported -> report(task, ExtensionProblem.Unsupported(loaded.reasons))
            CandidateLoad.NotAnExtension -> report(task, ExtensionProblem.NotAnExtension)
            CandidateLoad.NotOffered -> report(task, ExtensionProblem.NotOffered)
        }
    }

    /** Tries [checked] under [approval] and makes it active when it started. One package is tried at a time. */
    private suspend fun attempt(task: Task, checked: CandidateLoad.Checked, approval: PackageApproval) {
        update(task) { task.step = ExtensionStep.Trying }
        val caller = currentCoroutineContext()
        trying.withLock {
            val file = files.find(approval.digest) ?: return report(task, ExtensionProblem.NotDownloaded(RefreshProblem.NotStored))
            synchronized(lock) { damaged = damaged - approval.digest }
            val db = database()
            try {
                db.write { writer ->
                    // No other trial runs now, so one that is still recorded could not be cleared when it ended.
                    writer.activation.record(task.packageName).probing?.let(writer.activation::abandonProbe)
                    writer.activation.startProbe(approval, checked.snapshot)
                }
                synchronized(lock) { task.probing = approval }
                val outcome = trial.run(file, checked.candidate.inspected.entryClasses)
                synchronized(lock) { task.probing = null }
                if (outcome != TrialOutcome.Started) return report(task, ExtensionProblem.TrialFailed(approval.versionCode, outcome))
                db.write {
                    it.activation.activate(approval)
                    caller.ensureActive()
                }
            } finally {
                // Does nothing once the version is active.
                withContext(NonCancellable) { db.write { it.activation.abandonProbe(approval) } }
            }
        }
    }

    private fun ask(task: Task, question: Asked) = update(task) { asked[task.packageName] = question }

    private fun report(task: Task, problem: ExtensionProblem) = update(task) { problems[task.packageName] = problem }

    /** Applies [change] unless [task] was cancelled or replaced. */
    private fun update(task: Task, change: () -> Unit) {
        synchronized(lock) {
            if (tasks[task.packageName] !== task || task.job.isCancelled) return
            change()
            render()
        }
    }

    /**
     * Reads the versions and shows them, and ends what the repositories no longer allow. What began
     * or was asked meanwhile can rest on a later state, so only what was there before the read is
     * ended by it. When nothing can be read, what is shown stays.
     */
    private suspend fun publish() {
        listing.withLock {
            val before = synchronized(lock) { Before(tasks.values.toList(), tasks.values.filter { it.probing != null }, asked.values.toSet()) }
            val (stored, repositories) = try {
                database().read { it.activation.records() to it.catalog.repositories() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                return
            }
            synchronized(lock) {
                // Turning a repository off deletes its trials' records, also when it is on again by now.
                before.trials.filter { it.probing != null && stored[it.packageName]?.probing != it.probing }.forEach { it.job.cancel() }
                val current = repositories.filter { it.enabled }.associateBy { it.id }
                before.tasks.filter { it.repositoryId != null && it.repositoryId !in current }.forEach { it.job.cancel() }
                asked.values.removeAll { it in before.asked && it.snapshot != current[it.question.repositoryId]?.snapshot }
                show(stored, repositories)
            }
        }
    }

    /** Takes over what was read. Called under [lock]. */
    private fun show(stored: Map<String, ActivationRecord>, repositories: List<RepositoryRecord>) {
        records = stored
        enabled = repositories.filter { it.enabled }.mapTo(HashSet()) { it.id }
        render()
    }

    /** Shows the versions, what runs and what is asked now, all at once. Called under [lock]. */
    private fun render() {
        if (!ready) return
        val names = records.filterValues { it.active != null }.keys + tasks.keys + asked.keys + problems.keys
        mutableState.value = ExtensionsState(
            loaded = true,
            extensions = names.sorted().map { name ->
                val active = records[name]?.active
                ExtensionStatus(
                    packageName = name,
                    active = active,
                    standing = active?.standing(enabled, damaged) ?: Standing.Usable,
                    step = tasks[name]?.step,
                    // A task that asks is still running for a moment, and could not be started again.
                    question = asked[name]?.question.takeIf { name !in tasks },
                    problem = problems[name],
                )
            },
        )
    }

    private companion object {
        /** Far above the size of published extensions, and small enough to hold in memory. */
        const val MAX_PACKAGE_BYTES = 4 * 1024 * 1024
        const val MAX_DOWNLOADS = 3
    }
}
