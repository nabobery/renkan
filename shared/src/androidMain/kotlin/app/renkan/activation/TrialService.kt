package app.renkan.activation

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import app.renkan.catalog.CatalogLimits
import app.renkan.catalog.SourceId
import dalvik.system.InMemoryDexClassLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import uy.kohesive.injekt.Injekt

/**
 * Whether this is the process Android gives [TrialService]: one with an identity of its own, no
 * permissions and no access to the app's files. An [android.app.Application] must open nothing there.
 */
fun isIsolatedProcess(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Process.isIsolated() else Process.myUid() % 100_000 in 99_000..99_999

/**
 * Starts the code of one package and lets it create its sources, after starting the Runtime it uses
 * when there is one. It must be declared with `android:isolatedProcess="true"` and not exported, and
 * refuses to run anywhere else. It receives only open package files, class names and where to send
 * the answer. The code sees Android's classes and, through [ExtensionLibrary], those extensions are
 * built for. Those are Renkan's too, but nothing here holds anything of the library.
 */
class TrialService : Service() {

    private val used = AtomicBoolean()

    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TrialProtocol.START || !isIsolatedProcess() || !used.compareAndSet(false, true)) return false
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
            Injekt.provide(Application::class.java, ExtensionContext(applicationContext))
            Injekt.provide(NetworkHelper::class.java, NetworkHelper())
            // Android's own loader, so the library decides what else of this app is seen.
            val library = ExtensionLibrary(javaClass.classLoader!!, Context::class.java.classLoader)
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

    private fun start(code: OpenedCode, library: ClassLoader): List<ProvidedSource> {
        val loader = loaderOf(codeOf(code.file), library)
        val sources = code.entryClasses.flatMap { name ->
            val constructor = Class.forName(name, true, loader).getDeclaredConstructor()
            constructor.isAccessible = true
            when (val entry = constructor.newInstance()) {
                is SourceFactory -> entry.createSources()
                is Source -> listOf(entry)
                else -> throw IllegalArgumentException("$name is neither a source nor a factory of sources.")
            }
        }
        if (sources.size > CatalogLimits().maxSourcesPerPackage) throw IllegalArgumentException("The package has ${sources.size} sources.")
        return sources.map { ProvidedSource(SourceId(it.id), it.name, (it as? CatalogueSource)?.lang.orEmpty()) }
    }

    /** Sources look modules up in the background as well, so this waits a moment for the first and for others after it. */
    private fun RuntimeRegistration.awaitLookups() {
        val deadline = SystemClock.elapsedRealtime() + FIRST_LOOKUP_MILLIS
        while (lookups.isEmpty() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(POLL_MILLIS)
        if (lookups.isNotEmpty()) Thread.sleep(SETTLE_MILLIS)
    }

    private fun codeOf(file: ParcelFileDescriptor): List<ByteBuffer> {
        val code = TreeMap<Int, ByteBuffer>()
        var room = MAX_CODE_BYTES
        ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(file)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val number = PackageArchive.CODE_FILE.matchEntire(entry.name)?.groupValues?.get(1)?.let { it.ifEmpty { "1" }.toInt() } ?: continue
                val bytes = zip.readAtMost(room)
                room -= bytes.size
                if (code.put(number, ByteBuffer.wrap(bytes)) != null) throw IOException("The package has two files named ${entry.name}.")
            }
        }
        if (code.isEmpty()) throw IOException("The package has no code.")
        return code.values.toList()
    }

    private fun ZipInputStream.readAtMost(limit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val count = read(chunk)
            if (count == -1) return bytes.toByteArray()
            if (bytes.size() + count > limit) throw IOException("The package has too much code.")
            bytes.write(chunk, 0, count)
        }
    }

    private fun loaderOf(code: List<ByteBuffer>, library: ClassLoader): ClassLoader = when {
        code.size == 1 -> InMemoryDexClassLoader(code.single(), library)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 -> InMemoryDexClassLoader(code.toTypedArray(), library)
        else -> throw ClassNotFoundException("support for several code files, which needs Android 8.1")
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
        const val MAX_CODE_BYTES = 64 * 1024 * 1024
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
    private fun send(to: IBinder, code: Int, waits: Boolean = false, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            write(data)
            to.transact(code, data, null, if (waits) 0 else IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }
}
