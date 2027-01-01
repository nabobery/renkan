package app.renkan.source

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import app.renkan.activation.ExtensionCode
import app.renkan.activation.ExtensionContext
import app.renkan.activation.OpenedCode
import app.renkan.activation.TrialProtocol
import app.renkan.source.SourceProtocol.Kind
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Runs one source in the isolated process and answers what Renkan asks of it. [opened] is the
 * parcel of [SourceProtocol.OPEN]. The process has no secret, so nothing here guards one.
 */
internal class SourceHost(context: Context, opened: Parcel) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val answers = CompletableDeferred<SourceResponder>()
    private val calls = ConcurrentHashMap<Int, Job>()

    init {
        val code = OpenedCode(opened)
        val sourceId = opened.readLong()
        val settings = opened.createStringArrayList().orEmpty().chunked(2).associate { (key, value) -> key to value }
        val port = RenkanPort(opened.readStrongBinder())
        val line = Line(ParcelFileDescriptor.CREATOR.createFromParcel(opened))
        scope.launch {
            answer(line) { out ->
                try {
                    ExtensionCode.provide(ExtensionContext(context, mapOf("source_$sourceId" to settings)), port)
                    val source = code.use { ExtensionCode.start(it, ExtensionCode.library()) }.singleOrNull { it.id == sourceId }
                        ?: throw SourceFailure(SourceProblem.Unavailable, "The extension no longer has this source.")
                    answers.complete(SourceResponder(source))
                } catch (failure: Throwable) {
                    answers.completeExceptionally(failure)
                    throw failure
                }
                FramedOutput(out).finish()
            }
        }
    }

    fun onTransact(code: Int, data: Parcel): Boolean {
        when (code) {
            SourceProtocol.CALL -> {
                val number = data.readInt()
                val kind = Kind.entries[data.readInt()].call()
                val argument = data.createByteArray() ?: return false
                val line = Line(ParcelFileDescriptor.CREATOR.createFromParcel(data))
                val call = scope.launch(start = CoroutineStart.LAZY) { answer(line) { out -> answers.await().answer(kind, argument, out) } }
                calls[number] = call
                call.invokeOnCompletion {
                    calls -= number
                    // A call cancelled before it ran never used its line.
                    line.close()
                }
                call.start()
            }
            SourceProtocol.CANCEL -> calls[data.readInt()]?.cancel()
            else -> return false
        }
        return true
    }

    /** Lets [write] answer through [line]. What it throws is the answer instead, unless part of one was sent. */
    private suspend fun answer(line: Line, write: suspend (OutputStream) -> Unit) {
        line.use {
            try {
                write(line.output)
            } catch (failure: Throwable) {
                try {
                    FramedOutput(line.output).fail(SourceResponder.failureOf(failure))
                } catch (_: IOException) {
                    // Nobody waits for it any more.
                }
            }
        }
    }

    private fun Kind.call(): SourceCall = when (this) {
        Kind.Popular -> SourceCall.Popular
        Kind.Latest -> SourceCall.Latest
        Kind.Search -> SourceCall.Search
        Kind.Chapters -> SourceCall.Chapters
        Kind.Pages -> SourceCall.Pages
        Kind.Image -> SourceCall.Image
        Kind.Abilities -> SourceCall.Abilities
        Kind.Cover -> SourceCall.Cover
    }
}

/** Asks Renkan, on the other side of [renkan], for what the extension requests. */
private class RenkanPort(private val renkan: IBinder) : FetchPort {
    private val numbers = AtomicInteger()

    override fun start(request: FetchRequest): PendingFetch {
        val bytes = request.toBytes()
        if (bytes.size > FetchRequest.MAX_BYTES) throw SourceFailure(SourceProblem.TooLarge)
        val number = numbers.incrementAndGet()
        val (line, theirs) = Line.open()
        try {
            theirs.use {
                TrialProtocol.send(renkan, SourceProtocol.FETCH) { data ->
                    data.writeInt(number)
                    data.writeByteArray(bytes)
                    theirs.writeToParcel(data, 0)
                }
            }
        } catch (failure: Exception) {
            line.close()
            throw SourceFailure(SourceProblem.Unavailable, cause = failure)
        }
        return object : PendingFetch {
            override val answer: InputStream = line.input
            override fun close() {
                line.close()
                runCatching { TrialProtocol.send(renkan, SourceProtocol.ABORT) { it.writeInt(number) } }
            }
        }
    }
}
