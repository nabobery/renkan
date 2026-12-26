package app.renkan.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.renkan.activation.AndroidPackageInspector
import app.renkan.activation.ExtensionController
import app.renkan.activation.IsolatedTrial
import app.renkan.activation.isIsolatedProcess
import app.renkan.backup.BackupController
import app.renkan.backup.BackupWindows
import app.renkan.catalog.RepositoryController
import app.renkan.library.LibraryController
import app.renkan.library.access.ArchiveStaging
import app.renkan.library.downloads.AndroidNetworkPolicy
import app.renkan.library.downloads.DownloadExecution
import app.renkan.library.downloads.DownloadJobScheduler
import app.renkan.library.downloads.DownloadJobs
import app.renkan.library.downloads.HasDownloadJobs
import app.renkan.library.offline.ChapterDownloader
import app.renkan.library.offline.DownloadQueue
import app.renkan.library.offline.Downloads
import app.renkan.library.offline.OfflineChapters
import app.renkan.library.offline.OfflineStore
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

/**
 * Holds the library for the whole process, so imports and an open chapter continue across activity
 * recreation. The library, staged copies, pages kept for reading and downloaded chapters live in the
 * app's no-backup directory, because file grants and the keys of sources only work on this device.
 *
 * Android also creates this class in the process that runs extension code. Nothing is opened there.
 */
class RenkanApplication : Application(), HasSignInPages, HasDownloadJobs {
    val downloadExecution = DownloadExecution()
    val downloadScheduler by lazy { DownloadJobScheduler(this) }
    override lateinit var downloadJobs: DownloadJobs
        private set

    lateinit var picker: AndroidChapterPicker
        private set
    lateinit var library: LibraryController
        private set
    lateinit var backups: BackupController
        private set
    lateinit var backupWindows: BackupWindows
        private set
    lateinit var repositories: RepositoryController
        private set

    lateinit var extensions: ExtensionController
        private set
    lateinit var sources: SourceController
        private set
    override val signInPages = SignInPages(this)

    override fun onCreate() {
        super.onCreate()
        if (isIsolatedProcess()) return
        val data = noBackupFilesDir
        val documents = AndroidDocuments(contentResolver, ArchiveStaging(File(data, "staging").toPath(), MAX_STAGED_BYTES))
        picker = AndroidChapterPicker(contentResolver, documents)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sessions = isolatedSessions(this, scope, allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES)
        val secrets = KeystoreSecrets(File(data, "source-keys"))
        val gateway = SourceGateway({ library.openDatabase() }, sessions, { extensions }, secrets)
        val reading = PageReading(
            ReaderResources(ReaderLimits.Android, ArchiveStaging(File(data, "pages").toPath(), MAX_STAGED_BYTES)),
            AndroidPageImaging(),
        )
        // The reader and queue share one store, opened when either first needs it.
        val offlineStore = scope.async(start = CoroutineStart.LAZY) { OfflineStore.open(File(data, "offline").toPath(), library.openDatabase()) }
        val store: suspend () -> OfflineStore? = {
            try {
                offlineStore.await()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Another process owns the downloads, or they can't be read: chapters open from their sources.
                null
            }
        }
        library = LibraryController(
            databasePath = File(data, "library.db").path,
            documents = documents,
            picker = picker,
            grants = AndroidGrants(contentResolver),
            scope = scope,
            reading = reading,
            remoteChapters = gateway,
            links = gateway,
            beforeReading = { backups.current()::end },
            offline = OfflineChapters(store),
            downloads = Downloads({ library.openDatabase() }, store, gateway),
        )
        // Decoded pages don't count, since Android keeps bitmaps outside the heap.
        val available = Runtime.getRuntime().maxMemory() - ReaderLimits.Android.inputBytes - OTHER_HEAP_BYTES
        // Each activity chooses with its own picker, so there is none for the whole app.
        backups = BackupController({ null }, File(data, "backups").toPath(), library.state, available, scope)
        backupWindows = BackupWindows(backups)
        repositories = RepositoryController(library::openDatabase, scope, allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES)
        extensions = ExtensionController(
            database = library::openDatabase,
            repositories = repositories.state,
            scope = scope,
            directory = File(data, "extensions").toPath(),
            inspector = AndroidPackageInspector(packageManager),
            trial = sessions.apart(IsolatedTrial(this)),
            allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES,
        )
        sources = SourceController(
            library::openDatabase, gateway, secrets, library, reading, repositories.state, extensions.state, scope,
            allowLoopbackHttp = BuildConfig.LOOPBACK_REPOSITORIES, siteSignIn = signInPages,
        )
        signInPages.clearLeftOver()

        val network = AndroidNetworkPolicy(this)
        val queue = scope.async(start = CoroutineStart.LAZY) {
            val db = library.openDatabase()
            val files = offlineStore.await()
            DownloadQueue(db, gateway, ChapterDownloader(gateway, files, db), files, downloadExecution.mayRun, network).also {
                downloadExecution.onShown = it::shown
                it.start(scope)
            }
        }
        downloadJobs = DownloadJobs(downloadExecution, queue::await, library::openDatabase, release = {})
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0

            override fun onActivityStarted(activity: Activity) {
                if (++started == 1) {
                    downloadExecution.shown(true)
                    queue.start()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (--started == 0) downloadExecution.shown(false)
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
    }

    private companion object {
        /** The most a chapter may expand to, plus room for the archive's headers and directory. */
        const val MAX_STAGED_BYTES = 2L * 1024 * 1024 * 1024 + 64L * 1024 * 1024

        /** What the app takes beside an open chapter and a backup. */
        const val OTHER_HEAP_BYTES = 32L * 1024 * 1024
    }
}
