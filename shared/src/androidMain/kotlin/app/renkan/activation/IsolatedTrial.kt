package app.renkan.activation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tries a package in [TrialService], which Android starts in a process of its own and ends once
 * nothing is bound to it. The trial ends after [timeout].
 *
 * Android starts the service again and reconnects when its process dies. Only the first connection is
 * given the package, so code that ended its process never runs a second time.
 */
class IsolatedTrial(private val context: Context, private val timeout: Duration = 30.seconds) : PackageTrial {

    override suspend fun run(file: Path, entryClasses: List<String>): TrialOutcome {
        // The connection and its callbacks belong to the main thread, so none arrives after unbinding.
        return withContext(Dispatchers.Main.immediate) {
            ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY).use { connect(it, entryClasses) }
        }
    }

    private suspend fun connect(descriptor: ParcelFileDescriptor, entryClasses: List<String>): TrialOutcome {
        val outcome = CompletableDeferred<TrialOutcome>()
        val connection = object : ServiceConnection {
            private var connected = false

            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (connected || outcome.isCompleted) return
                connected = true
                try {
                    TrialProtocol.start(service, descriptor, entryClasses) { outcome.complete(it) }
                } catch (_: RemoteException) {
                    outcome.complete(TrialOutcome.Died)
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                outcome.complete(TrialOutcome.Died)
            }

            override fun onBindingDied(name: ComponentName) {
                outcome.complete(TrialOutcome.Died)
            }

            override fun onNullBinding(name: ComponentName) {
                outcome.complete(TrialOutcome.Unavailable)
            }
        }
        return try {
            val bound = context.bindService(Intent(context, TrialService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (bound) withTimeoutOrNull(timeout) { outcome.await() } ?: TrialOutcome.TimedOut else TrialOutcome.Unavailable
        } catch (_: SecurityException) {
            TrialOutcome.Unavailable
        } finally {
            context.unbindService(connection)
        }
    }
}
