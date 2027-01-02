package app.renkan.android

import android.app.Application
import app.renkan.activation.AndroidPackageInspector
import app.renkan.activation.ExtensionController
import app.renkan.activation.IsolatedTrial
import app.renkan.activation.PackageFiles
import app.renkan.activation.isIsolatedProcess
import app.renkan.backup.AndroidScheduleCapacity
import app.renkan.backup.BackupController
import app.renkan.backup.BackupTreePicker
import app.renkan.backup.BackupWindows
import app.renkan.backup.ScheduledBackups
import app.renkan.backup.androidScheduledBackups
import app.renkan.catalog.RepositoryController
import app.renkan.library.LibraryController
import app.renkan.library.SettingsController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.downloads.AndroidNetworkPolicy
import app.renkan.library.downloads.DownloadExecution
import app.renkan.library.downloads.DownloadJobScheduler
import app.renkan.library.downloads.DownloadJobs
import app.renkan.library.downloads.HasDownloadJobs
import app.renkan.library.offline.DownloadRuntime
import app.renkan.library.offline.LazyOfflineStore
import app.renkan.library.offline.OfflineChapters
import app.renkan.library.offline.OfflineStore
import app.renkan.library.refresh.AndroidBattery
import app.renkan.library.refresh.AndroidRefreshNotices
import app.renkan.library.refresh.HasRefreshJobs
import app.renkan.library.refresh.LibraryRefresh
import app.renkan.library.refresh.RefreshJob
import app.renkan.library.refresh.RefreshJobScheduler
import app.renkan.library.refresh.RefreshJobs
import app.renkan.library.refresh.asRunner
import app.renkan.library.refresh.refreshScheduleListener
import app.renkan.reader.AndroidPageImaging
import app.renkan.reader.PageReading
import app.renkan.reader.ReaderLimits
import app.renkan.reader.ReaderResources
import app.renkan.source.HasSignInPages
import app.renkan.source.KeystoreSecrets
import app.renkan.source.SignInPages
import app.renkan.source.SourceController
import app.renkan.source.SourceGateway
import app.renkan.source.isolatedSessions
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Holds the library for the whole process, so imports and an open chapter continue across activity
 * recreation. The library, staged copies, pages kept for reading and downloaded chapters live in the
 * app's no-backup directory, because file grants and the keys of sources only work on this device.
 *
 * Android also creates this class in the process that runs extension code. Nothing is opened there.
 */
class RenkanApplication : Application(), HasSignInPages, HasDownloadJobs, HasRefreshJobs {

    lateinit var picker: AndroidChapterPicker
        private set
    lateinit var library: LibraryController
        private set
    lateinit var settings: SettingsController
        private set
    lateinit var downloads: DownloadRuntime
        private set
    override lateinit var downloadJobs: DownloadJobs
        private set
    private val execution = DownloadExecution()
    private val downloadScheduler by lazy { DownloadJobScheduler(this) }
    private val visibility = DownloadVisibility(execution)
    val downloadsMayRun: StateFlow<Boolean> = visibility.mayRun

    fun activityShown(shown: Boolean) = visibility.shown(shown)

    lateinit var backups: BackupController
        private set
    lateinit var backupWindows: BackupWindows
        private set

    /** Daily copies to a chosen folder, or null while Android has no measured [AndroidScheduleCapacity]. */
    var schedule: ScheduledBackups? = null
        private set
    lateinit var repositories: RepositoryController
        private set

    lateinit var extensions: ExtensionController
        private set
    lateinit var sources: SourceController
        private set
    override val signInPages = SignInPages(this)

    lateinit var refresh: LibraryRefresh
        private set
    override lateinit var refreshJobs: RefreshJobs
        private set

    override fun onCreate() {
        super.onCreate()
        if (isIsolatedProcess()) return
        val data = noBackupFilesDir
        val documents = AndroidDocuments(contentResolver, ArchiveStaging(File(data, "staging").toPath(), MAX_STAGED_BYTES))
        picker = AndroidChapterPicker(contentResolver, documents)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sessions = isolatedSessions(this, scope, allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES)
        val secrets = KeystoreSecrets(File(data, "source-keys"))
        val gateway = SourceGateway(
            { library.openDatabase() }, sessions, { extensions }, secrets, onDownloadsQueued = { downloads.ruleDownloadsQueued(it) },
        )
        val reading = PageReading(
            ReaderResources(ReaderLimits.Android, ArchiveStaging(File(data, "pages").toPath(), MAX_STAGED_BYTES)),
            AndroidPageImaging(),
        )
        val libraryReady = CompletableDeferred<LibraryController>()
        val offlineStore = LazyOfflineStore {
            val owner = libraryReady.await()
            OfflineStore.open(File(data, "offline").toPath(), owner.openDatabase(), onCompleted = owner::downloadCompleted)
        }
        val store = offlineStore::get
        val network = AndroidNetworkPolicy(this)
        downloads = DownloadRuntime(
            { library.openDatabase() }, store, gateway, downloadsMayRun, network, scope,
            remote = gateway,
            onBackgroundRequested = { unmeteredOnly -> check(downloadScheduler.backgroundStarted(execution, unmeteredOnly)) },
            onPersonRequested = { unmeteredOnly -> downloadScheduler.personStarted(execution, unmeteredOnly) },
        )
        val packages = PackageFiles.android(File(data, "extensions").toPath())
        library = LibraryController(
            databasePath = File(data, "library.db").path,
            packageFormat = packages.format,
            documents = documents,
            picker = picker,
            grants = AndroidGrants(contentResolver),
            scope = scope,
            reading = reading,
            remoteChapters = gateway,
            links = gateway,
            onEditionRemoved = { downloads.queue?.editionRemoved(it) },
            beforeReading = { backups.current()::end },
            offlineStore = store,
            offline = OfflineChapters(store),
            downloads = downloads.readerRequests,
        )
        libraryReady.complete(library)
        // Decoded pages don't count, since Android keeps bitmaps outside the heap.
        val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Android.inputBytes - OTHER_HEAP_BYTES
        // Each activity chooses with its own picker, so there is none for the whole app.
        backups = BackupController({ null }, File(data, "backups").toPath(), library.state, available, scope)
        backupWindows = BackupWindows(backups)
        schedule = androidScheduledBackups(
            this, library, backups, scope, visibility.anyShown, BackupTreePicker { picker.pickBackupTree() }, AndroidScheduleCapacity.measured,
        )
        repositories = RepositoryController(library::openDatabase, scope, library.packageFormat.host, allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES)
        extensions = ExtensionController(
            database = library::openDatabase,
            repositories = repositories.state,
            scope = scope,
            files = packages,
            inspector = AndroidPackageInspector(packageManager),
            trial = sessions.apart(IsolatedTrial(this)),
            allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES,
        )
        sources = SourceController(
            library::openDatabase, gateway, secrets, library, reading, repositories.state, extensions.state, scope,
            allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES, siteSignIn = signInPages,
        )
        signInPages.clearLeftOver()
        visibility.onShown = downloads::shown
        downloadJobs = DownloadJobs(
            execution,
            queue = { checkNotNull(downloads.open()).queue },
            database = library::openDatabase,
            release = { execution.releaseAfterStop(downloads.queue) { sessions.endIdle() } },
            onUnmeteredRequired = downloads::scheduleBackground,
        )
        val battery = AndroidBattery(this)
        refresh = LibraryRefresh(library::openDatabase, gateway, network.kind, battery.low, scope, onDownloadsQueued = downloads.ruleDownloadsQueued)
        val job = RefreshJob(library::openDatabase, refresh.asRunner(), AndroidRefreshNotices(this, R.drawable.ic_launcher_monochrome), network.kind, battery.low)
        // A job may have started the source process with no one else using it. Once it stops, nothing keeps that running.
        refreshJobs = RefreshJobs(library::openDatabase, job, RefreshJobScheduler(this), prepare = battery::recheck) { sessions.endIdle() }
        settings = SettingsController(
            library::openDatabase, scope,
            onRefreshScheduleChanged = refreshScheduleListener(refreshJobs::sync),
            onDownloadSettingsChanged = downloads::settingsChanged,
        )
        scope.launch { refreshJobs.sync() }
    }

    private companion object {
        /** The most a chapter may expand to, plus room for the archive's headers and directory. */
        const val MAX_STAGED_BYTES = 2L * 1024 * 1024 * 1024 + 64L * 1024 * 1024

        /** What the app takes beside an open chapter and a backup. */
        const val OTHER_HEAP_BYTES = 32L * 1024 * 1024
    }
}

internal class DownloadVisibility(private val execution: DownloadExecution = DownloadExecution()) {
    private var shownActivities = 0
    private val shownAny = MutableStateFlow(false)
    val mayRun = execution.mayRun
    var onShown by execution::onShown

    /** Whether any activity is started, apart from the jobs that also let downloads run. */
    val anyShown: StateFlow<Boolean> = shownAny.asStateFlow()

    fun shown(shown: Boolean) {
        shownActivities = if (shown) shownActivities + 1 else (shownActivities - 1).coerceAtLeast(0)
        shownAny.value = shownActivities > 0
        execution.shown(shownActivities > 0)
    }
}
