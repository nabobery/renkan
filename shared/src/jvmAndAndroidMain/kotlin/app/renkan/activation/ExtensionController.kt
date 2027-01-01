package app.renkan.activation

import app.renkan.catalog.CatalogPackage
import app.renkan.catalog.HttpCatalogTransport
import app.renkan.catalog.PackageSupport
import app.renkan.catalog.RepositoriesState
import app.renkan.catalog.RepositoryFetcher
import app.renkan.library.storage.LibraryDatabase
import app.renkan.library.storage.LibraryReader
import app.renkan.library.storage.LibraryStaleStateException
import app.renkan.library.storage.LibraryWriter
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * The code of a checked package: its [file] and the classes to start it with, and the [approval] it runs
 * under, which a desktop start checks again against the file.
 */
data class PackageCode(val file: Path, val entryClasses: List<String>, val approval: PackageApproval? = null)

/** The [code] of an active version, checked just now, and whether it [usesRuntime]. */
class ActiveCode(val code: PackageCode, val usesRuntime: Boolean)

/** Finds the code of extensions in use, to run their sources. */
fun interface ActivePackages {
    /**
     * The code of version [digest] of [packageName], or null unless that is the active version, its
     * repository is on and its file is whole. Ask just before each use.
     */
    suspend fun code(packageName: String, digest: Sha256): ActiveCode?
}

/** Runs a package's code where it can reach nothing of Renkan's. */
fun interface PackageTrial {
    /**
     * Starts [tried] once and creates its sources, after starting [runtime] in the same place when
     * there is one. Returning or being cancelled ends whatever still runs of both.
     */
    suspend fun run(tried: PackageCode, runtime: PackageCode?): TrialReport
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
 * removing a repository stops its tasks. An extension that uses the Runtime runs together with the
 * active one. A trial is recorded for both, so whatever ends the use of either ends what runs. Questions, problems and what the code was seen
 * to do live only as long as this controller.
 *
 * [database] returns the library's one open database. Close this controller before the library.
 */
class ExtensionController internal constructor(
    private val database: suspend () -> LibraryDatabase,
    repositories: Flow<RepositoriesState>,
    private val scope: CoroutineScope,
    private val files: PackageFiles,
    fetcher: RepositoryFetcher,
    private val inspector: PackageInspector,
    private val trial: PackageTrial,
) : Extensions, ActivePackages {

    /**
     * [files] must hold packages of this device's one format in private storage, which [inspector]
     * reads. [allowLoopbackHttp] accepts plain HTTP to this device, only for builds that replay fixtures.
     */
    constructor(
        database: suspend () -> LibraryDatabase,
        repositories: Flow<RepositoriesState>,
        scope: CoroutineScope,
        files: PackageFiles,
        inspector: PackageInspector,
        trial: PackageTrial,
        allowLoopbackHttp: Boolean = false,
    ) : this(
        database,
        repositories,
        scope,
        files,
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

    /** What could not be read at the start. Only another start or installation looks again. */
    private var unreadable = emptySet<Sha256>()

    /** How often each file was installed or tried again, so a failed read that began before does not count against it. */
    private val repairs = HashMap<Sha256, Int>()
    private val tasks = HashMap<String, Task>()
    private val asked = HashMap<String, Asked>()
    private val problems = HashMap<String, ExtensionProblem>()
    private var runtimeOffers = emptyList<RuntimeOffer>()
    private val declarations = HashMap<Sha256, Declarations>()

    /** What the last run of the stored versions showed, by the digest of their file. */
    private val runs = HashMap<Sha256, Run>()

    /** The version of each package that was tried last and did not become active. */
    private val failed = HashMap<String, Sha256>()
    private var ready = false

    /** Held from reading the versions until showing them, so what is shown never goes back to an earlier read. */
    private val listing = Mutex()

    private class Task(val packageName: String, val repositoryId: RepositoryId?, var step: ExtensionStep) {
        lateinit var job: Job

        /** What runs, from when that is stored until it ended: the version, and the Runtime beside it. */
        var probing = emptyList<PackageApproval>()
    }

    private class UnreadablePackageException(val packageName: String, cause: IOException) : Exception(cause)

    private class Declarations(inspected: InspectedPackage) {
        val usesRuntime = inspected.usesRuntime
        val warning = inspected.contentWarning
    }

    private class Run(val report: TrialReport, val runtime: Sha256?)

    /** The active Runtime, its code and the number of the catalog its repository had published then. */
    private class UsableRuntime(val version: PackageApproval, val code: PackageCode, val snapshot: Long)

    /** What was read of the library at one moment. */
    private class Stored(val records: Map<String, ActivationRecord>, val repositories: List<RepositoryRecord>, val runtimeOffers: List<RuntimeOffer>)

    private class Asked(val question: ExtensionQuestion, val checked: CandidateLoad.Checked? = null)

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
                    if (repository?.enabled != true || repository.snapshot != question.snapshot) throw LibraryStaleStateException("The repository changed meanwhile.")
                    it.catalog.approveOrigin(question.repositoryId, question.origin)
                }
                load(task, question.repositoryId)
            }
            is ExtensionQuestion.Approve -> begin(packageName, question.repositoryId, ExtensionStep.Trying) { attempt(it, checkNotNull(answered.checked), question.request) }
        }
    }

    override fun check(packageName: String) {
        synchronized(lock) {
            val active = records[packageName]?.active?.takeIf { it.standing() == Standing.Usable } ?: return
            if (!ready || packageName in tasks) return
            task(packageName, active.repositoryId, ExtensionStep.Checking) { recheck(it, active) }
        }.start()
    }

    override fun cancel(packageName: String) {
        synchronized(lock) {
            tasks[packageName]?.takeIf { it.step != ExtensionStep.Removing }?.job?.cancel()
            asked -= packageName
            forgetProblem(packageName)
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

    override suspend fun code(packageName: String, digest: Sha256): ActiveCode? {
        state.first { it.loaded }
        fun isUsable() = synchronized(lock) { ready && records[packageName]?.active?.let { it.digest == digest && it.standing() == Standing.Usable } == true }
        val repairsBefore = synchronized(lock) { repairs[digest] }
        if (!isUsable()) return null
        val file = files.find(digest)
        val inspected = file?.let { inspectCode(it) }
        if (file == null || inspected == null) {
            synchronized(lock) {
                if (repairs[digest] == repairsBefore) {
                    damaged = damaged + digest
                    render()
                }
            }
            return null
        }
        val active = synchronized(lock) { records[packageName]?.active }
        return ActiveCode(PackageCode(file, inspected.entryClasses, active), inspected.usesRuntime).takeIf { isUsable() }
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
            val unread = HashSet<Sha256>()
            val broken = stored.filterTo(HashSet()) {
                try {
                    files.find(it) == null
                } catch (_: IOException) {
                    // It may be whole, so its version is kept and only not used until the next start.
                    unread += it
                    false
                }
            }
            val (found, afterwards) = db.write { it.activation.recover(broken, unread) to it.stored() }
            try {
                files.keepOnly(found.values.flatMapTo(HashSet()) { it.record.digests })
            } catch (_: IOException) {
                // What could not be deleted only takes up space. The next start tries again.
            }
            val active = found.values.mapNotNull { it.record.active }.filter { it.packageName != RuntimePackage.NAME && it.digest !in broken && it.digest !in unread }
            val inspected = active.associate { it.digest to inspectActive(it.digest) }
            synchronized(lock) {
                damaged = broken
                // What one of these needs is unknown, so nothing may say that it can be used.
                unreadable = unread + inspected.filterValues { it == null }.keys
                inspected.forEach { (digest, facts) -> if (facts != null) declarations[digest] = facts }
                for ((packageName, recovery) in found) {
                    val outcome = recovery.outcome
                    if (outcome is RecoveryOutcome.Restored) {
                        problems[packageName] = ExtensionProblem.Restored(outcome.damaged.versionCode)
                    } else if (recovery.interrupted != null && !(packageName == RuntimePackage.NAME && recovery.interrupted == recovery.record.active)) {
                        // The active Runtime mostly runs beside an extension, whose trial it was then.
                        problems[packageName] = ExtensionProblem.Interrupted(recovery.interrupted.versionCode)
                    }
                }
                ready = true
                show(afterwards)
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
        forgetProblem(packageName)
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
        } catch (failure: UnreadablePackageException) {
            report(task, ExtensionProblem.NotRead(failure.packageName))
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
                    val previous = synchronized(lock) { records[task.packageName]?.active?.let { declarations[it.digest]?.warning } }
                    val question = ExtensionQuestion.Approve(
                        repositoryId, candidate.repository.name, candidate.listed, verdict.request, verdict.reasons,
                        loaded.snapshot, candidate.inspected.contentWarning, previous,
                    )
                    ask(task, Asked(question, loaded))
                }
                is CandidateVerdict.Rejected -> report(task, ExtensionProblem.Rejected(verdict.problems))
            }
            is CandidateLoad.NeedsApproval -> ask(task, Asked(ExtensionQuestion.ContactOrigin(repositoryId, loaded.repositoryName, loaded.use, loaded.origin, loaded.snapshot)))
            is CandidateLoad.NotDownloaded -> report(task, ExtensionProblem.NotDownloaded(loaded.problem))
            is CandidateLoad.Unsupported -> report(task, ExtensionProblem.Unsupported(loaded.reasons))
            CandidateLoad.NotAnExtension -> report(task, ExtensionProblem.NotAnExtension)
            CandidateLoad.NotRead -> report(task, ExtensionProblem.NotRead(task.packageName))
            CandidateLoad.NotOffered -> report(task, ExtensionProblem.NotOffered)
        }
    }

    /** Tries [checked] under [approval] and makes it active when it started with the sources its repository lists. */
    private suspend fun attempt(task: Task, checked: CandidateLoad.Checked, approval: PackageApproval) {
        update(task) { task.step = ExtensionStep.Trying }
        val caller = currentCoroutineContext()
        trying.withLock {
            val file = reading(approval) { files.find(it) } ?: return report(task, ExtensionProblem.NotDownloaded(RefreshProblem.NotStored))
            synchronized(lock) {
                damaged = damaged - approval.digest
                unreadable = unreadable - approval.digest
                repairs[approval.digest] = (repairs[approval.digest] ?: 0) + 1
            }
            probe(task, approval, checked.candidate.inspected, file, checked.candidate.listed, checked.snapshot) {
                it.activation.activate(approval)
                caller.ensureActive()
            }
        }
    }

    /** Runs [active] again. Only a listing of the same version says which sources it should have. */
    private suspend fun recheck(task: Task, active: PackageApproval) {
        trying.withLock {
            val inspected = reading(active, ::inspect)
            val file = reading(active) { files.find(it) }
            if (inspected == null || file == null) return update(task) { damaged = damaged + active.digest }
            val repositoryId = checkNotNull(active.repositoryId)
            val (snapshot, catalog) = database().read {
                // What is shown can be older, when it could not be read again after an update.
                if (it.activation.record(active.packageName).active != active) throw LibraryStaleStateException("Another version became active meanwhile.")
                it.catalog.repository(repositoryId)?.snapshot to it.catalog.catalog(repositoryId)
            }
            val listed = catalog?.packages?.firstOrNull { it.packageName == active.packageName && it.versionCode == active.versionCode }
            probe(task, active, inspected, file, listed, snapshot ?: throw LibraryStaleStateException("The repository was removed.")) {}
        }
    }

    /**
     * Runs [version] while that is recorded, judges it, and calls [accept] in the transaction that
     * follows a success. [listed] is from the catalog its repository published as [snapshot]. One
     * package runs at a time, so this is called while holding [trying].
     */
    private suspend fun probe(
        task: Task,
        version: PackageApproval,
        inspected: InspectedPackage,
        file: Path,
        listed: CatalogPackage?,
        snapshot: Long,
        accept: (LibraryWriter) -> Unit,
    ) {
        synchronized(lock) { declarations[version.digest] = Declarations(inspected) }
        val runtime = if (inspected.usesRuntime) usableRuntime() else null
        val running = listOfNotNull(version, runtime?.version)
        val db = database()
        try {
            db.write { writer ->
                // No other trial runs now, so one that is still recorded could not be cleared when it ended.
                running.forEach { code -> writer.activation.record(code.packageName).probing?.let(writer.activation::abandonProbe) }
                writer.activation.startProbe(version, snapshot)
                if (runtime != null) {
                    if (writer.activation.record(RuntimePackage.NAME).active != runtime.version) throw LibraryStaleStateException("The Runtime changed meanwhile.")
                    writer.activation.startProbe(runtime.version, runtime.snapshot)
                }
            }
            synchronized(lock) { task.probing = running }
            // Whatever ended a trial before this was noted would not stop the task.
            db.read { it.requireRecorded(running) }
            val report = trial.run(PackageCode(file, inspected.entryClasses, version), runtime?.code)
            synchronized(lock) { task.probing = emptyList() }
            val problem = problemOf(version, report, listed)
            db.write { writer ->
                writer.requireRecorded(running)
                if (problem == null) accept(writer)
                // Together with the result, so ending here leaves no trial that counts as interrupted.
                running.forEach(writer.activation::abandonProbe)
            }
            val run = Run(report, runtime?.version?.digest)
            if (problem == null) {
                synchronized(lock) { runs[version.digest] = run }
            } else {
                update(task) {
                    problems[task.packageName] = problem
                    failed[task.packageName] = version.digest
                    runs[version.digest] = run
                }
            }
        } finally {
            // Does nothing once the trial was judged.
            withContext(NonCancellable) { db.write { writer -> running.forEach(writer.activation::abandonProbe) } }
        }
    }

    /** Turning off or removing the repository of one of [running] ends its trial for good, also when the repository is on again. */
    private fun LibraryReader.requireRecorded(running: List<PackageApproval>) {
        if (running.any { activation.record(it.packageName).probing != it }) throw LibraryStaleStateException("The trial has ended.")
    }

    private fun problemOf(version: PackageApproval, report: TrialReport, listed: CatalogPackage?): ExtensionProblem? {
        val outcome = report.outcome
        if (outcome !is TrialOutcome.Started) return ExtensionProblem.TrialFailed(version.versionCode, outcome)
        if (version.packageName == RuntimePackage.NAME) return if (report.modules.isEmpty()) ExtensionProblem.NoModules(version.versionCode) else null
        val differences = listed?.differencesFrom(outcome.sources).orEmpty()
        return if (differences.isEmpty()) null else ExtensionProblem.SourcesDiffer(version.versionCode, differences)
    }

    /** The active Runtime, or null when there is none that may be used. */
    private suspend fun usableRuntime(): UsableRuntime? {
        val (active, repositories) = database().read { it.activation.record(RuntimePackage.NAME).active to it.catalog.repositories() }
        val enabled = repositories.filter { it.enabled }.associateBy { it.id }
        if (active?.format != files.format || synchronized(lock) { active.standing(enabled.keys, damaged, unreadable) } != Standing.Usable) return null
        val file = reading(active) { files.find(it) }
        val inspected = reading(active, ::inspect)
        if (file == null || inspected == null) {
            synchronized(lock) { damaged = damaged + active.digest }
            return null
        }
        return UsableRuntime(active, PackageCode(file, inspected.entryClasses, active), enabled.getValue(checkNotNull(active.repositoryId)).snapshot)
    }

    private suspend fun inspectActive(digest: Sha256): Declarations? = try {
        inspect(digest)?.let(::Declarations)
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        null
    }

    private suspend fun inspect(digest: Sha256): InspectedPackage? = files.find(digest)?.let { inspectCode(it) }

    private suspend fun inspectCode(file: Path): InspectedPackage? = inspector.inspect(file)?.takeIf { it.format == files.format }

    /** Runs [read] on the file of [version], so a failure is not taken for one of the library. */
    private suspend fun <T> reading(version: PackageApproval, read: suspend (Sha256) -> T): T = try {
        read(version.digest)
    } catch (failure: IOException) {
        throw UnreadablePackageException(version.packageName, failure)
    }

    private fun ask(task: Task, question: Asked) = update(task) { asked[task.packageName] = question }

    private fun report(task: Task, problem: ExtensionProblem) = update(task) { problems[task.packageName] = problem }

    /** Called under [lock]. */
    private fun forgetProblem(packageName: String) {
        problems -= packageName
        failed -= packageName
    }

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
            val before = synchronized(lock) { Before(tasks.values.toList(), tasks.values.filter { it.probing.isNotEmpty() }, asked.values.toSet()) }
            val stored = try {
                database().read { it.stored() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                return
            }
            synchronized(lock) {
                // Turning a repository off deletes its trials' records, also when it is on again by now.
                before.trials.filter { task -> task.probing.any { stored.records[it.packageName]?.probing != it } }.forEach { it.job.cancel() }
                val current = stored.repositories.filter { it.enabled }.associateBy { it.id }
                before.tasks.filter { it.repositoryId != null && it.repositoryId !in current }.forEach { it.job.cancel() }
                asked.values.removeAll { it in before.asked && it.question.snapshot != current[it.question.repositoryId]?.snapshot }
                show(stored)
            }
        }
    }

    private fun LibraryReader.stored() = Stored(
        activation.records(),
        catalog.repositories(),
        catalog.repositoriesListing(RuntimePackage.NAME).mapNotNull { repository ->
            val runtime = catalog.catalog(repository.id)?.packages?.firstOrNull { it.packageName == RuntimePackage.NAME }
            if (runtime?.support(files.format.host) == PackageSupport.Supported) RuntimeOffer(repository.id, repository.published?.name.orEmpty()) else null
        },
    )

    /** Takes over what was read. Called under [lock]. */
    private fun show(stored: Stored) {
        records = stored.records
        runtimeOffers = stored.runtimeOffers
        enabled = stored.repositories.filter { it.enabled }.mapTo(HashSet()) { it.id }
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
                val run = runs[active?.digest]
                ExtensionStatus(
                    packageName = name,
                    active = active,
                    standing = active?.standing() ?: Standing.Usable,
                    step = tasks[name]?.step,
                    // A task that asks is still running for a moment, and could not be started again.
                    question = asked[name]?.question.takeIf { name !in tasks },
                    problem = problems[name],
                    sources = (run?.report?.outcome as? TrialOutcome.Started)?.sources,
                    modules = if (name == RuntimePackage.NAME) run?.report?.modules.orEmpty() else emptyList(),
                    runtime = (failed[name] ?: active?.digest)?.takeIf { declarations[it]?.usesRuntime == true && name != RuntimePackage.NAME }?.let(::runtimeFor)
                        // Only the active version can be checked again.
                        ?.takeUnless { it == RuntimeStatus.NotTried && failed[name] != null && failed[name] != active?.digest },
                    activeUsesRuntime = active != null && declarations[active.digest]?.usesRuntime == true && name != RuntimePackage.NAME,
                )
            },
        )
    }

    /** Called under [lock]. */
    private fun PackageApproval.standing(): Standing =
        if (format == files.format) standing(enabled, damaged, unreadable) else Standing.Damaged

    /** Called under [lock]. */
    private fun runtimeFor(digest: Sha256): RuntimeStatus {
        val active = records[RuntimePackage.NAME]?.active
        // A run that failed before it asked for anything shows nothing of the Runtime.
        val run = runs[digest]?.takeIf { it.report.outcome is TrialOutcome.Started || it.report.lookups.isNotEmpty() }
        return runtimeStatus(active, active?.standing() ?: Standing.Usable, runtimeOffers, run?.report, run?.runtime)
    }

    private companion object {
        const val MAX_DOWNLOADS = 3
    }
}
