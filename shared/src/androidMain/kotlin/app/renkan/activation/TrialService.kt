package app.renkan.activation

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import app.renkan.catalog.SourceId
import app.renkan.source.SourceHost
import app.renkan.source.SourceProtocol
import eu.kanade.tachiyomi.source.CatalogueSource
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether this is the process Android gives [TrialService]: one with an identity of its own, no
 * permissions and no access to the app's files. An [android.app.Application] must open nothing there.
 */
fun isIsolatedProcess(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Process.isIsolated() else Process.myUid() % 100_000 in 99_000..99_999

/**
 * Starts the code of one package and lets it create its sources, after starting the Runtime it uses
 * when there is one, or runs one source of an active package for as long as Renkan asks it for
 * something. Either uses up the process, which ends afterwards. It must be declared with `android:isolatedProcess="true"` and not exported, and
 * refuses to run anywhere else. It receives only open package files, class names and where to send
 * the answers. The code sees Android's classes and, through [ExtensionLibrary], those extensions are
 * built for. Those are Renkan's too, but nothing here holds anything of the library.
 */
class TrialService : Service() {

    override fun onBind(intent: Intent): IBinder = object : Binder() {
        private var source: SourceHost? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (!isIsolatedProcess()) return false
            if (code == TrialProtocol.END) Process.killProcess(Process.myPid())
            source?.let { return it.onTransact(code, data) }
            if (code != TrialProtocol.START && code != SourceProtocol.OPEN || !used.compareAndSet(false, true)) return false
            if (code == SourceProtocol.OPEN) {
                source = SourceHost(applicationContext, data)
                return true
            }
            val tried = OpenedCode(data)
            val runtime = if (data.readInt() == 1) OpenedCode(data) else null
            val answer = data.readStrongBinder()
            thread(name = "trial") {
                val report = tried.use { runtime.use { run(tried, runtime) { TrialProtocol.runtimeStarting(answer, it) } } }
                TrialProtocol.answer(answer, report)
            }
            return true
        }
    }

    private fun run(tried: OpenedCode, runtime: OpenedCode?, onRuntimeStarting: (Boolean) -> Unit): TrialReport {
        var registration: RuntimeRegistration? = null
        val outcome = try {
            ExtensionCode.provide(ExtensionContext(applicationContext)) { throw IOException("Renkan makes no requests while it tries an extension.") }
            val library = ExtensionCode.library()
            if (runtime != null) {
                onRuntimeStarting(true)
                start(runtime, library)
                // Observed before the extension starts, because its sources may look modules up as they are created.
                registration = RuntimeRegistration.observe()
                onRuntimeStarting(false)
            }
            val sources = start(tried, library)
            // Without a Runtime beside it, the package may be the Runtime.
            if (runtime != null) registration?.awaitLookups() else registration = RuntimeRegistration.observe()
            TrialOutcome.Started(sources)
        } catch (failure: Throwable) {
            failure.toOutcome()
        }
        return TrialReport(outcome, registration?.modules.orEmpty(), registration?.lookups.orEmpty())
    }

    private fun start(code: OpenedCode, library: ClassLoader): List<ProvidedSource> =
        ExtensionCode.start(code, library).map { ProvidedSource(SourceId(it.id), it.name, (it as? CatalogueSource)?.lang.orEmpty()) }

    /** Sources look modules up in the background as well, so this waits a moment for the first and for others after it. */
    private fun RuntimeRegistration.awaitLookups() {
        val deadline = SystemClock.elapsedRealtime() + FIRST_LOOKUP_MILLIS
        while (lookups.isEmpty() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(POLL_MILLIS)
        if (lookups.isNotEmpty()) Thread.sleep(SETTLE_MILLIS)
    }

    private fun Throwable.toOutcome(): TrialOutcome {
        val causes = generateSequence(this) { it.cause ?: it.suppressed.firstOrNull() }.take(MAX_CAUSES).toList()
        // The innermost names what is missing, and those around it only the classes that needed it. Android 8 attaches it as suppressed.
        val missing = causes.lastOrNull { it is ClassNotFoundException || it is NoClassDefFoundError || it is IncompatibleClassChangeError }
        if (missing != null) return TrialOutcome.Incompatible(missing.message.orEmpty().let { NAMED_CLASS.find(it)?.groupValues?.get(1) ?: it })
        val reported = causes.firstOrNull { it !is InvocationTargetException && it !is ExceptionInInitializerError } ?: this
        return TrialOutcome.Failed("${reported.javaClass.name}: ${reported.message}")
    }

    private companion object {
        /** Of the process, because Android can give another service the process whose code has not ended. */
        val used = AtomicBoolean()

        const val MAX_CAUSES = 20

        /** How Android's loader quotes the class it did not find, before it lists where it looked. */
        val NAMED_CLASS = Regex("""^Didn't find class "([^"]+)"""")
        const val FIRST_LOOKUP_MILLIS = 2_000
        const val SETTLE_MILLIS = 500L
        const val POLL_MILLIS = 20L
    }
}

/** An open package file and the classes to start it with. */
internal class OpenedCode(val file: ParcelFileDescriptor, val entryClasses: List<String>) : AutoCloseable by file {

    constructor(from: Parcel) : this(ParcelFileDescriptor.CREATOR.createFromParcel(from), from.createStringArrayList().orEmpty())

    fun writeTo(parcel: Parcel) {
        file.writeToParcel(parcel, 0)
        parcel.writeStringList(entryClasses)
    }
}

/** What crosses between Renkan and [TrialService]. The service's side runs untrusted code, so its answer is read as such. */
internal object TrialProtocol {
    const val START = IBinder.FIRST_CALL_TRANSACTION
    private const val ANSWER = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val RUNTIME_STARTING = IBinder.FIRST_CALL_TRANSACTION + 2

    /** Ends the process. Handled on a Binder thread, so code that holds up every other thread ends too. */
    const val END = IBinder.FIRST_CALL_TRANSACTION + 3

    /** Ends the process of [service], which is unbound already, and waits for that. Unbinding alone may leave it running. */
    suspend fun end(service: IBinder) {
        val ended = CompletableDeferred<Unit>()
        val recipient = IBinder.DeathRecipient { ended.complete(Unit) }
        try {
            service.linkToDeath(recipient, 0)
            send(service, END) {}
        } catch (_: RemoteException) {
            return
        }
        withTimeoutOrNull(MAX_ENDING) { ended.await() }
        service.unlinkToDeath(recipient, 0)
    }

    fun start(service: IBinder, tried: OpenedCode, runtime: OpenedCode?, onRuntimeStarting: (Boolean) -> Unit, onAnswer: (TrialReport) -> Unit) = send(service, START) { data ->
        tried.writeTo(data)
        data.writeInt(if (runtime == null) 0 else 1)
        runtime?.writeTo(data)
        data.writeStrongBinder(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                // The default handler would also serve dump and shell requests, which write to files the caller passes.
                when (code) {
                    RUNTIME_STARTING -> onRuntimeStarting(data.readInt() == 1)
                    ANSWER -> onAnswer(data.createByteArray()?.let(TrialAnswer::decode) ?: TrialReport(TrialOutcome.Failed("Its answer is not one Renkan can read.")))
                    else -> return false
                }
                return true
            }
        })
    }

    /**
     * Tells that the Runtime [starts] now, or that it did and the package it runs beside is next.
     * Returns when Renkan knows, so the end of this process is not put down to the other one.
     */
    fun runtimeStarting(to: IBinder, starts: Boolean) = send(to, RUNTIME_STARTING, waits = true) { it.writeInt(if (starts) 1 else 0) }

    fun answer(to: IBinder, report: TrialReport) = send(to, ANSWER) { it.writeByteArray(TrialAnswer.encode(report)) }

    /** Returns at once unless it [waits], so a service that does not respond holds up no thread of Renkan's. */
    fun send(to: IBinder, code: Int, waits: Boolean = false, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            write(data)
            to.transact(code, data, null, if (waits) 0 else IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    private val MAX_ENDING = 5.seconds
}
