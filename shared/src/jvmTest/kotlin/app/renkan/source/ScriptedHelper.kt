package app.renkan.source

import app.renkan.activation.ProvidedSource
import app.renkan.activation.TrialAnswer
import app.renkan.activation.TrialOutcome
import app.renkan.activation.TrialReport
import app.renkan.catalog.SourceId
import app.renkan.source.SourceWire.text
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * A stand-in for a desktop helper, which tests start as a plain child JVM. It runs no extension code
 * and confines nothing. Its first argument says how it behaves:
 *
 * - `echo` answers the open once its code came whole, each call with its argument, and an image or cover with what it fetches at the address in it.
 *   It answers a trial once its code came whole with one source, [TRIAL_SOURCE].
 * - `code` behaves as `echo`, but answers every other call with [TestCode.summary] of the code it received.
 * - `noisy` writes a lot to its error stream first, then behaves as `echo`.
 * - `duplicate` behaves as `echo` but ends the answer to each call twice.
 * - `crash` exits before it says hello.
 * - `wrong-version` says hello in version 2.
 * - `silent` says hello, then never reads or writes again.
 * - `hang` answers the open, then never reads or writes again.
 * - `fetch-hang` answers the open, fetches at the address of its first call, then never reads again.
 * - `wrong-type`, `malformed-length`, `oversize-length` and `flood` say hello, then answer their first call with that.
 * - `unknown-call` says hello, then answers its first call on an ID 100 higher.
 * - `hello-late` sends part of an answer before its hello.
 * - `fetch-backwards <address>` answers the open, then fetches at the address as fetch 5 and then fetch 3.
 * - `held` answers the open, then holds the answer to its first call until a second call comes, answers both, and ends when asked.
 * - `close-output` says hello, closes its output and runs on.
 * - `cut-frame` says hello, then ends within the frame that answers its first call.
 * - `dribble` behaves as `echo` for its first call, with its answer one byte at a time.
 * - `credit-overflow <address>` answers the open, fetches at the address, then gives credit for it before reading anything.
 *
 * Each `trial-` mode takes a trial and all its code, then breaks the trial's answer in one way: `trial-truncated`
 * cuts the report and ends the answer, `trial-no-end` sends the report and never ends the answer, `trial-break`
 * sends the report, then a fetch, which no trial may make, then ends the answer, `trial-disconnect` sends the
 * report and exits, and `trial-extra` sends a byte after the report and ends the answer. `trial-early` answers a
 * trial whole as soon as it comes and never reads its code. `trial-after-malformed` and `trial-after-truncated`
 * answer the trial whole, then, once asked to end, send a frame of another version or a frame cut short and exit.
 */
internal object ScriptedHelper {
    /** The source every trial of an `echo` helper finds. */
    val TRIAL_SOURCE = ProvidedSource(SourceId(77), "Echo", "en")

    @JvmStatic
    fun main(args: Array<String>) {
        val input = FileInputStream(FileDescriptor.`in`)
        val output = BufferedOutputStream(FileOutputStream(FileDescriptor.out))
        // Nothing else may write to the stream frames go on.
        System.setOut(System.err)
        val mode = args.firstOrNull() ?: "echo"
        val reader = HelperFrameReader(input, HelperSide.Helper)
        val writer = HelperFrameWriter(output)
        fun send(frame: HelperFrame) = synchronized(writer) {
            writer.write(frame)
            writer.flush()
        }
        fun raw(type: Int, id: Int, length: Int, version: Int = HelperWire.VERSION) {
            DataOutputStream(output).run {
                writeByte(version)
                writeByte(type)
                writeInt(id)
                writeInt(length)
                flush()
            }
        }
        fun firstCall(): HelperFrame {
            while (true) {
                val frame = reader.next() ?: exitProcess(0)
                if (frame.type == HelperFrameType.Call) return frame
                if (frame.type == HelperFrameType.Open) {
                    send(HelperFrame(HelperFrameType.Answer, 0, framed(byteArrayOf(1))))
                    send(HelperFrame(HelperFrameType.AnswerEnd, 0))
                }
            }
        }
        val report = framed(TrialAnswer.encode(TrialReport(TrialOutcome.Started(listOf(TRIAL_SOURCE)))))
        fun takeTrial(): HelperFrame {
            while (true) {
                val frame = reader.next() ?: exitProcess(0)
                if (frame.type == HelperFrameType.Trial) return frame
            }
        }
        fun takeTrialCode() {
            val code = HelperCodeReader(HelperWire.trial(takeTrial().payload)!!)
            while (!code.complete) {
                val frame = reader.next() ?: exitProcess(0)
                if (frame.type == HelperFrameType.Code) code.take(frame.payload)
            }
        }
        fun answerOpen() {
            while (reader.next()?.type != HelperFrameType.Open) Unit
            send(HelperFrame(HelperFrameType.Answer, 0, framed(byteArrayOf(1))))
            send(HelperFrame(HelperFrameType.AnswerEnd, 0))
        }
        when (mode) {
            "crash" -> exitProcess(3)
            "hello-late" -> send(HelperFrame(HelperFrameType.Answer, 0, byteArrayOf(1)))
            "wrong-version" -> raw(HelperFrameType.Hello.code, 0, 0, version = 2)
            else -> send(HelperFrame(HelperFrameType.Hello, 0))
        }
        when (mode) {
            "echo", "duplicate", "code" -> Echo(reader, ::send, duplicate = mode == "duplicate", describe = mode == "code").run()
            "noisy" -> {
                repeat(1024) { System.err.write(ByteArray(1024) { 'x'.code.toByte() }) }
                Echo(reader, ::send, duplicate = false, describe = false).run()
            }
            "hang" -> answerOpen()
            "fetch-hang" -> {
                answerOpen()
                val (_, argument) = HelperWire.call(firstCall().payload)!!
                send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", SourceWire.pages(argument)!!.single().url, emptyList(), null).toBytes()))
            }
            "wrong-type" -> raw(99, firstCall().id, 0)
            "held" -> {
                val held = firstCall()
                val next = firstCall()
                for (call in listOf(held, next)) {
                    send(HelperFrame(HelperFrameType.Answer, call.id, framed(HelperWire.call(call.payload)!!.second)))
                    send(HelperFrame(HelperFrameType.AnswerEnd, call.id))
                }
                while (reader.next()?.type.let { it != null && it != HelperFrameType.Close }) Unit
                exitProcess(0)
            }
            "close-output" -> output.close()
            "cut-frame" -> {
                raw(HelperFrameType.Answer.code, firstCall().id, 100)
                output.write(ByteArray(10))
                output.flush()
                exitProcess(1)
            }
            "dribble" -> {
                val call = firstCall()
                val (_, argument) = HelperWire.call(call.payload)!!
                val bytes = java.io.ByteArrayOutputStream().also { out ->
                    HelperFrameWriter(out).run {
                        write(HelperFrame(HelperFrameType.Answer, call.id, framed(argument)))
                        write(HelperFrame(HelperFrameType.AnswerEnd, call.id))
                    }
                }.toByteArray()
                for (byte in bytes) {
                    output.write(byte.toInt())
                    output.flush()
                    Thread.sleep(2)
                }
                // Closing comes as it does to any helper.
                while (reader.next()?.type.let { it != null && it != HelperFrameType.Close }) Unit
                exitProcess(0)
            }
            "unknown-call" -> send(HelperFrame(HelperFrameType.Answer, firstCall().id + 100, byteArrayOf(1)))
            "trial-truncated" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report.copyOf(report.size - 3)))
                send(HelperFrame(HelperFrameType.AnswerEnd, 0))
            }
            "trial-no-end" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report))
            }
            "trial-break" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report))
                send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", "https://example.invalid/", emptyList(), null).toBytes()))
                send(HelperFrame(HelperFrameType.AnswerEnd, 0))
            }
            "trial-disconnect" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report))
                exitProcess(0)
            }
            "trial-extra" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report + byteArrayOf(7)))
                send(HelperFrame(HelperFrameType.AnswerEnd, 0))
            }
            "trial-after-malformed", "trial-after-truncated" -> {
                takeTrialCode()
                send(HelperFrame(HelperFrameType.Answer, 0, report))
                send(HelperFrame(HelperFrameType.AnswerEnd, 0))
                while (reader.next()?.type.let { it != null && it != HelperFrameType.Close }) Unit
                if (mode == "trial-after-malformed") {
                    raw(HelperFrameType.Answer.code, 0, 0, version = 2)
                } else {
                    raw(HelperFrameType.Answer.code, 0, 100)
                    output.write(ByteArray(10))
                    output.flush()
                }
                exitProcess(0)
            }
            "trial-early" -> {
                takeTrial()
                send(HelperFrame(HelperFrameType.Answer, 0, report))
                send(HelperFrame(HelperFrameType.AnswerEnd, 0))
            }
            "fetch-backwards" -> {
                answerOpen()
                val request = FetchRequest("GET", args[1], emptyList(), null).toBytes()
                send(HelperFrame(HelperFrameType.Fetch, 5, request))
                send(HelperFrame(HelperFrameType.Fetch, 3, request))
            }
            "credit-overflow" -> {
                answerOpen()
                send(HelperFrame(HelperFrameType.Fetch, 1, FetchRequest("GET", args[1], emptyList(), null).toBytes()))
                send(HelperFrame(HelperFrameType.FetchCredit, 1, HelperWire.credit(1)))
            }
            "malformed-length" -> raw(HelperFrameType.Answer.code, firstCall().id, -1)
            "oversize-length" -> raw(HelperFrameType.Answer.code, firstCall().id, HelperWire.MAX_DATA + 1)
            "flood" -> {
                val id = firstCall().id
                // Bytes that no reader of a framed body would take for its end.
                val chunk = ByteArray(HelperWire.MAX_DATA) { 0x7F }
                while (true) send(HelperFrame(HelperFrameType.Answer, id, chunk))
            }
        }
        Thread.sleep(Long.MAX_VALUE)
    }

    private fun framed(bytes: ByteArray): ByteArray = java.io.ByteArrayOutputStream().also { out ->
        FramedOutput(out).run {
            write(bytes)
            finish()
        }
    }.toByteArray()

    /** Serves calls as an extension's process would, within the credit each side gives the other. */
    private class Echo(private val reader: HelperFrameReader, private val send: (HelperFrame) -> Unit, private val duplicate: Boolean, private val describe: Boolean) {
        private val lock = Object()
        private val credit = HashMap<Int, Int>()
        private val ended = HashSet<Int>()
        private val answers = HashMap<Int, FetchAnswer>()
        private var fetches = 0
        private var code: HelperCodeReader? = null
        private var trial = false

        fun run() {
            while (true) {
                val frame = reader.next() ?: exitProcess(0)
                val id = frame.id
                when (frame.type) {
                    HelperFrameType.Open -> {
                        check(code == null) { "A second open." }
                        code = HelperCodeReader(HelperWire.open(frame.payload)!!.code)
                    }
                    HelperFrameType.Trial -> {
                        check(code == null) { "A second start." }
                        code = HelperCodeReader(HelperWire.trial(frame.payload)!!)
                        trial = true
                    }
                    HelperFrameType.Code -> code!!.run {
                        take(frame.payload)
                        val answer = if (trial) TrialAnswer.encode(TrialReport(TrialOutcome.Started(listOf(TRIAL_SOURCE)))) else byteArrayOf(1)
                        if (complete) serve(0) { FramedOutput(it).run { write(answer); finish() } }
                    }
                    HelperFrameType.Call -> {
                        val (kind, argument) = HelperWire.call(frame.payload)!!
                        check(code!!.complete) { "A call before the code came whole." }
                        serve(id) { out ->
                            when {
                                describe && kind != SourceCall.Image && kind != SourceCall.Cover -> FramedOutput(out).run { write(TestCode.summary(code!!.code())); finish() }
                                else -> answer(kind, argument, out)
                            }
                        }
                    }
                    HelperFrameType.Cancel -> finish(id)
                    HelperFrameType.AnswerCredit -> synchronized(lock) {
                        credit[id]?.let { credit[id] = it + HelperWire.credit(frame.payload)!! }
                        lock.notifyAll()
                    }
                    HelperFrameType.FetchData -> synchronized(lock) { answers[id] }?.take(frame.payload)
                    HelperFrameType.FetchEnd -> synchronized(lock) { answers.remove(id) }?.end()
                    HelperFrameType.Close -> exitProcess(0)
                    else -> error("Not for a helper: ${frame.type}")
                }
            }
        }

        private fun answer(kind: SourceCall, argument: ByteArray, out: OutputStream) = when (kind) {
            SourceCall.Image -> image(SourceWire.pages(argument)!!.single().url, out)
            SourceCall.Cover -> image(SourceWire.whole(argument) { it.text(SourceWire.MAX_ADDRESS) }!!, out)
            else -> FramedOutput(out).run { write(argument); finish() }
        }

        private fun serve(id: Int, answer: (OutputStream) -> Unit) {
            synchronized(lock) { credit[id] = HelperWire.WINDOW }
            thread(isDaemon = true) {
                try {
                    answer(Answer(id))
                } catch (_: Exception) {
                    // Cancelled, or its fetch failed, which an answer cut short says.
                }
                finish(id)
                if (duplicate && id != 0) send(HelperFrame(HelperFrameType.AnswerEnd, id))
            }
        }

        private fun finish(id: Int) = synchronized(lock) {
            if (!ended.add(id)) return
            credit -= id
            send(HelperFrame(HelperFrameType.AnswerEnd, id))
            lock.notifyAll()
        }

        private fun image(address: String, out: OutputStream) {
            val answer = fetch(FetchRequest("GET", address, emptyList(), null))
            FetchHead.read(FramedInput(answer).readAtMost(HelperWire.MAX_REQUEST)) ?: throw IOException("No head.")
            val body = FramedInput(answer).readBytes()
            FramedOutput(out).run {
                write(SourceWire.bytes { writeLong(body.size.toLong()) })
                finish()
            }
            FramedOutput(out).run {
                write(body)
                finish()
            }
        }

        private fun fetch(request: FetchRequest): InputStream {
            // Fetch IDs must reach Renkan in the order they grow.
            return synchronized(lock) {
                val id = ++fetches
                FetchAnswer(id).also {
                    answers[id] = it
                    send(HelperFrame(HelperFrameType.Fetch, id, request.toBytes()))
                }
            }
        }

        /** What Renkan sends for one call, as far as its credit goes. Sending holds [lock], so no data follows its end. */
        private inner class Answer(private val id: Int) : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                var from = offset
                while (from < offset + length) synchronized(lock) {
                    while (id !in ended && credit.getValue(id) == 0) lock.wait()
                    if (id in ended) throw IOException("Cancelled.")
                    val count = minOf(offset + length - from, credit.getValue(id), HelperWire.MAX_DATA)
                    send(HelperFrame(HelperFrameType.Answer, id, bytes.copyOfRange(from, from + count)))
                    credit[id] = credit.getValue(id) - count
                    from += count
                }
            }
        }

        /** The answer to one fetch, which gives Renkan credit as it is read. */
        private inner class FetchAnswer(val id: Int) : InputStream() {
            private val chunks = ArrayDeque<ByteArray>()
            private var offset = 0
            private var ended = false
            private var read = 0

            fun take(bytes: ByteArray) = synchronized(this) {
                chunks.addLast(bytes)
                (this as Object).notifyAll()
            }

            fun end() = synchronized(this) {
                ended = true
                (this as Object).notifyAll()
            }

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val (count, grant) = synchronized(this) {
                    while (chunks.isEmpty() && !ended) (this as Object).wait()
                    val chunk = chunks.firstOrNull() ?: return -1
                    val count = minOf(length, chunk.size - this.offset)
                    chunk.copyInto(bytes, offset, this.offset, this.offset + count)
                    this.offset += count
                    if (this.offset == chunk.size) {
                        chunks.removeFirst()
                        this.offset = 0
                    }
                    read += count
                    val grant = if (read >= HelperWire.WINDOW / 4 && !ended) read.also { read = 0 } else 0
                    count to grant
                }
                if (grant > 0) send(HelperFrame(HelperFrameType.FetchCredit, id, HelperWire.credit(grant)))
                return count
            }
        }
    }
}
