package app.renkan.activation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tries a package in [TrialService], together with the Runtime it uses, if any. Android starts the
 * service in a process of its own and ends it once nothing is bound to it. The trial ends after
 * [timeout].
 *
 * Android starts the service again and reconnects when its process dies. Only the first connection is
 * given the packages, so code that ended its process never runs a second time.
 */
class IsolatedTrial(private val context: Context, private val timeout: Duration = 30.seconds) : PackageTrial {

    override suspend fun run(tried: PackageCode, runtime: PackageCode?): TrialReport {
        // The connection and its callbacks belong to the main thread, so none arrives after unbinding.
        return withContext(Dispatchers.Main.immediate) {
            tried.open().use { opened -> if (runtime == null) connect(opened, null) else runtime.open().use { connect(opened, it) } }
        }
    }

    private fun PackageCode.open() = OpenedCode(ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY), entryClasses)

    private suspend fun connect(tried: OpenedCode, runtime: OpenedCode?): TrialReport {
        val report = CompletableDeferred<TrialReport>()
        val runtimeStarting = AtomicBoolean()
        val connection = object : ServiceConnection {
            private var connected = false
            var service: IBinder? = null

            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (connected || report.isCompleted) return
                connected = true
                this.service = service
                try {
                    TrialProtocol.start(service, tried, runtime, onRuntimeStarting = runtimeStarting::set) { report.complete(it) }
                } catch (_: RemoteException) {
                    report.complete(TrialReport(TrialOutcome.Died))
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                report.complete(TrialReport(TrialOutcome.Died))
            }

            override fun onBindingDied(name: ComponentName) {
                report.complete(TrialReport(TrialOutcome.Died))
            }

            override fun onNullBinding(name: ComponentName) {
                report.complete(TrialReport(TrialOutcome.Unavailable))
            }
        }
        return try {
            val bound = context.bindService(Intent(context, TrialService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) return TrialReport(TrialOutcome.Unavailable)
            val ended = withTimeoutOrNull(timeout) { report.await() } ?: TrialReport(TrialOutcome.TimedOut)
            if (runtimeStarting.get()) ended.copy(outcome = TrialOutcome.RuntimeFailed(ended.outcome)) else ended
        } catch (_: SecurityException) {
            TrialReport(TrialOutcome.Unavailable)
        } finally {
            context.unbindService(connection)
            connection.service?.let { withContext(NonCancellable) { TrialProtocol.end(it) } }
        }
    }
}
