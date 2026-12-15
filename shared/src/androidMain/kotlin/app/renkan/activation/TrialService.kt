package app.renkan.activation

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import dalvik.system.InMemoryDexClassLoader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Whether this is the process Android gives [TrialService]: one with an identity of its own, no
 * permissions and no access to the app's files. An [android.app.Application] must open nothing there.
 */
fun isIsolatedProcess(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Process.isIsolated() else Process.myUid() % 100_000 in 99_000..99_999

/**
 * Starts the code of one package. It must be declared with `android:isolatedProcess="true"` and not
 * exported, and refuses to run anywhere else. It receives only an open package file, class names and
 * where to send the answer, and the code it loads sees no class but Android's own.
 */
class TrialService : Service() {

    private val used = AtomicBoolean()

    override fun onBind(intent: Intent): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != TrialProtocol.START || !isIsolatedProcess() || !used.compareAndSet(false, true)) return false
            val file = ParcelFileDescriptor.CREATOR.createFromParcel(data)
            val entryClasses = data.createStringArrayList().orEmpty()
            val answer = data.readStrongBinder()
            thread(name = "trial") { TrialProtocol.answer(answer, start(file, entryClasses)) }
            return true
        }
    }

    private fun start(file: ParcelFileDescriptor, entryClasses: List<String>): TrialOutcome = try {
        val loader = loaderOf(codeOf(file))
        entryClasses.forEach { name ->
            val constructor = Class.forName(name, true, loader).getDeclaredConstructor()
            constructor.isAccessible = true
            constructor.newInstance()
        }
        TrialOutcome.Started
    } catch (failure: Throwable) {
        failure.toOutcome()
    }

    private fun codeOf(file: ParcelFileDescriptor): List<ByteBuffer> {
        val code = TreeMap<Int, ByteBuffer>()
        var room = MAX_CODE_BYTES
        ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(file)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val number = CODE_FILE.matchEntire(entry.name)?.groupValues?.get(1)?.let { it.ifEmpty { "1" }.toInt() } ?: continue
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

    private fun loaderOf(code: List<ByteBuffer>): ClassLoader {
        // Android's own classes only: neither Renkan's nor the libraries it happens to use.
        val parent = Context::class.java.classLoader
        return when {
            code.size == 1 -> InMemoryDexClassLoader(code.single(), parent)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 -> InMemoryDexClassLoader(code.toTypedArray(), parent)
            else -> throw ClassNotFoundException("support for several code files, which needs Android 8.1")
        }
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
        val CODE_FILE = Regex("""classes(\d{0,3})\.dex""")
    }
}

/** What crosses between Renkan and [TrialService]. The service's side runs untrusted code, so its answer is read as such. */
internal object TrialProtocol {
    const val START = IBinder.FIRST_CALL_TRANSACTION
    private const val ANSWER = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val MAX_TEXT = 300

    private const val STARTED = 1
    private const val INCOMPATIBLE = 2
    private const val FAILED = 3

    fun start(service: IBinder, file: ParcelFileDescriptor, entryClasses: List<String>, onAnswer: (TrialOutcome) -> Unit) = send(service, START) { data ->
        file.writeToParcel(data, 0)
        data.writeStringList(entryClasses)
        data.writeStrongBinder(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                // The default handler would also serve dump and shell requests, which write to files the caller passes.
                if (code != ANSWER) return false
                val outcome = when (data.readInt()) {
                    STARTED -> TrialOutcome.Started
                    INCOMPATIBLE -> TrialOutcome.Incompatible(data.text())
                    FAILED -> TrialOutcome.Failed(data.text())
                    else -> return false
                }
                onAnswer(outcome)
                return true
            }
        })
    }

    fun answer(to: IBinder, outcome: TrialOutcome) = send(to, ANSWER) { data ->
        when (outcome) {
            TrialOutcome.Started -> data.writeInt(STARTED)
            is TrialOutcome.Incompatible -> data.run { writeInt(INCOMPATIBLE); writeString(outcome.missing.take(MAX_TEXT)) }
            is TrialOutcome.Failed -> data.run { writeInt(FAILED); writeString(outcome.reason.take(MAX_TEXT)) }
            TrialOutcome.Died, TrialOutcome.TimedOut, TrialOutcome.Unavailable -> error("Only Renkan finds this out.")
        }
    }

    private fun Parcel.text(): String = readString().orEmpty().take(MAX_TEXT).map { if (it.isISOControl()) ' ' else it }.joinToString("")

    /** Returns at once, so a service that does not respond holds up no thread of the sender. */
    private fun send(to: IBinder, code: Int, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            write(data)
            to.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }
}
