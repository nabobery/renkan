package app.renkan.source

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import app.renkan.activation.OpenedCode
import app.renkan.activation.TrialProtocol
import app.renkan.activation.TrialService
import app.renkan.source.SourceProtocol.Kind
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs sources in the isolated process Android has for extension code, one at a time. Trials must
 * run through [SourceSessions.apart] of what this returns, since they use the same process.
 * [allowLoopbackHttp] accepts plain HTTP to this device, only for builds that replay fixtures.
 */
fun isolatedSessions(context: Context, scope: CoroutineScope, allowLoopbackHttp: Boolean = false): SourceSessions =
    SourceSessions(IsolatedSources(context, allowLoopbackHttp), scope)

/**
 * Runs sources in [TrialService], whose process has no access to the library, files, network or
 * settings of Renkan. It can only ask for requests, which a [SourceBroker] checks and makes here.
 *
 * Android has one such process at a time for all extensions. So only one source or trial may run,
 * and whoever starts them keeps them apart.
 */
internal class IsolatedSources(
    private val context: Context,
    private val allowLoopbackHttp: Boolean,
    private val timeout: Duration = 30.seconds,
    /** Longer than one request may take, so a server that stalls is reported as such. */
    private val callTimeout: Duration = 90.seconds,
    private val requestTimeout: Duration = 60.seconds,
    /** Returns once the time an image has left is over. */
    private val imageDeadline: suspend (Duration) -> Unit = { delay(it) },
    private val brokerOf: (SourceAccess) -> SourceBroker = { SourceBroker(it, allowLoopbackHttp, deadline = requestTimeout) },
) : SourceRunner {

    override suspend fun start(start: SourceStart): RunningSource {
        var started: RunningSource? = null
        try {
            return withContext(Dispatchers.Main.immediate) { connect(start).also { started = it } }
        } catch (failure: CancellationException) {
            // Cancelling can arrive after it started, when nobody would be left to end it.
            started?.end()
            throw failure
        }
    }

    private suspend fun connect(start: SourceStart): RunningSource {
        val broker = try {
            brokerOf(start.access)
        } catch (failure: IllegalArgumentException) {
            throw SourceFailure(SourceProblem.AddressRefused, cause = failure)
        }
        val connected = CompletableDeferred<IBinder?>()
        val connection = SourceConnection(connected)
        val bound = try {
            context.bindService(Intent(context, TrialService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (failure: SecurityException) {
            // The connection may be registered even though the system refused it.
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) {
            }
            throw SourceFailure(SourceProblem.PermissionDenied, cause = failure)
        }
        val service = try {
            if (!bound) throw SourceFailure(SourceProblem.Unavailable)
            withTimeoutOrNull(timeout) {
                connected.await() ?: throw SourceFailure(SourceProblem.Unavailable)
            } ?: throw SourceFailure(SourceProblem.TimedOut)
        } catch (failure: Throwable) {
            context.unbindService(connection)
            throw failure
        }
        val guest = BinderGuest(context, connection, service)
        val source = SourceRelay(guest, broker, callTimeout, imageDeadline, endContext = Dispatchers.Main.immediate)
        try {
            source.awaitOpen(guest.open(start, source), timeout)
        } catch (failure: Throwable) {
            // Its code may have made requests while it started.
            source.end()
            throw failure
        }
        return source
    }
}

/**
 * Android starts the service again when its process dies. Only the first connection is used, so code
 * that ended its process never runs a second time.
 */
private class SourceConnection(private val connected: CompletableDeferred<IBinder?>) : ServiceConnection {
    @Volatile
    var died = false
        private set

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        connected.complete(service)
    }

    override fun onServiceDisconnected(name: ComponentName) {
        died = true
        connected.complete(null)
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
}

private class BinderGuest(
    private val context: Context,
    private val connection: SourceConnection,
    private val service: IBinder,
) : SourceGuest {
    @Volatile
    private var failed = false

    override val died: Boolean get() = connection.died || failed

    private fun port(source: SourceRelay) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                SourceProtocol.FETCH -> {
                    val number = data.readInt()
                    val request = data.createByteArray()
                    val line = data.readDescriptor()?.let(Line::receive) ?: return false
                    source.fetch(number, request, line)
                }
                SourceProtocol.ABORT -> source.abort(data.readInt())
                else -> return false
            }
            return true
        }
    }

    fun open(start: SourceStart, source: SourceRelay): Line {
        return OpenedCode(ParcelFileDescriptor.open(start.code.file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY), start.code.entryClasses).use { code ->
            transact(SourceProtocol.OPEN) { data ->
                code.writeTo(data)
                data.writeLong(start.sourceId.value)
                data.writeStringList(start.settings.flatMap { listOf(it.key, it.value) })
                data.writeStrongBinder(port(source))
            }
        }
    }

    override fun call(number: Int, kind: SourceCall, argument: ByteArray): Line = transact(SourceProtocol.CALL) { data ->
        data.writeInt(number)
        data.writeInt(kind.protocolKind().ordinal)
        data.writeByteArray(argument)
    }

    private fun SourceCall.protocolKind(): Kind = when (this) {
        SourceCall.Popular -> Kind.Popular
        SourceCall.Latest -> Kind.Latest
        SourceCall.Search -> Kind.Search
        SourceCall.Chapters -> Kind.Chapters
        SourceCall.Pages -> Kind.Pages
        SourceCall.Image -> Kind.Image
        SourceCall.Abilities -> Kind.Abilities
        SourceCall.Cover -> Kind.Cover
    }

    override fun cancel(number: Int) {
        TrialProtocol.send(service, SourceProtocol.CANCEL) { it.writeInt(number) }
    }

    /** Sends [code] with what [write] adds and a line, whose other end it keeps. */
    private fun transact(code: Int, write: (Parcel) -> Unit): Line {
        val (line, theirs) = Line.open()
        try {
            theirs.use {
                TrialProtocol.send(service, code) { data ->
                    write(data)
                    theirs.writeToParcel(data, 0)
                }
            }
        } catch (failure: RemoteException) {
            line.close()
            failed = true
            throw SourceFailure(SourceProblem.Failed, "The extension ended unexpectedly.", failure)
        }
        return line
    }

    override suspend fun end() {
        context.unbindService(connection)
        TrialProtocol.end(service)
    }

    private fun Parcel.readDescriptor(): ParcelFileDescriptor? = runCatching { ParcelFileDescriptor.CREATOR.createFromParcel(this) }.getOrNull()
}
