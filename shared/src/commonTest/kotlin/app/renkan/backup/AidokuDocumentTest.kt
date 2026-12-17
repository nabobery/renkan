package app.renkan.backup

import app.renkan.backup.BackupProblem.*
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async

class AidokuDocumentTest {

    private val sample = backup("manga" to listOf(mangaRow("book")), "chapters" to listOf(chapterRow("a"), chapterRow("b")))

    private suspend fun jsonProblem(text: String, limits: BackupLimits = BackupLimits()) = aidokuProblem(text.encodeToByteArray(), limits)

    @Test
    fun aRepeatedJsonKeyIsRefusedWhereverItIs() = decoding {
        listOf(
            """{"manga":[],"date":1,"date":1}""",
            "{\"manga\":[],\"date\":1,\"d\\u0061te\":2}",
            """{"date":1,"manga":[],"unknown":{"x":1,"x":1}}""",
            """{"date":1,"manga":[],"unknown":[{"deep":{"x":1,"x":1}}]}""",
            """{"date":1,"manga":[],"other":1,"manga":[]}""",
        ).forEach { assertEquals(MalformedDocument(DocumentFault.RepeatedKey), jsonProblem(it), it) }
        assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku("""{"date":1,"manga":[],"a":{"x":1},"b":{"x":1}}""".encodeToByteArray()))
    }

    @Test
    fun malformedJsonIsRefused() = decoding {
        mapOf(
            """{"manga":[],"date":1} x""" to DocumentFault.TrailingData,
            """{"manga":[],"date":1}{}""" to DocumentFault.TrailingData,
            """{"manga":[],"date":1,}""" to DocumentFault.Syntax,
            """{"manga":[],"date":01}""" to DocumentFault.Syntax,
            """{"manga":[],"date":NaN}""" to DocumentFault.Syntax,
            """{"manga":[],date:1}""" to DocumentFault.Syntax,
            """{"manga":[],"date":1e999}""" to DocumentFault.BadNumber,
            """{"manga":[],"date":1,"name":"\x"}""" to DocumentFault.BadText,
            "{\"manga\":[],\"date\":1,\"name\":\"\\uD800\"}" to DocumentFault.BadText,
            "{\"manga\":[],\"date\":1,\"name\":\"\n\"}" to DocumentFault.BadText,
            """{"manga":[],"date":1,"name":"""" to DocumentFault.Truncated,
        ).forEach { (text, fault) -> assertEquals(MalformedDocument(fault), jsonProblem(text), text) }
        assertEquals(MalformedDocument(DocumentFault.BadText), aidokuProblem("{\"manga\":[],\"date\":1,\"a".encodeToByteArray() + 0xFF.toByte() + "\":1}".encodeToByteArray()))
        assertEquals(MalformedDocument(DocumentFault.TooDeep), jsonProblem("""{"date":1,"manga":[],"x":""" + "[".repeat(100_000)))
    }

    /** A date, even with a version, is in many files. Only a table Aidoku defines tells them apart. */
    @Test
    fun aFileWithoutADateAndAKnownTableIsNotAidokus() = decoding {
        val date = "date" to PlistDate(1.0)
        listOf(
            emptyMap(),
            mapOf("name" to "x"),
            mapOf(date),
            mapOf(date, "version" to "0.9.1"),
            mapOf(date, "version" to "0.9.1", "settings" to unlocked, "sourceLists" to emptyList<Any>()),
            mapOf(date, "records" to listOf(mapOf("id" to 1))),
            mapOf("manga" to emptyList<Any>()),
            mapOf("version" to 2, "mangas" to emptyList<Any>(), "categories" to emptyList<Any>()),
            mapOf(date, "version" to 2, "mangas" to emptyList<Any>(), "categories" to emptyList<Any>()),
        ).forEach { root ->
            assertEquals(Json, jsonProblem(json(root)), "$root")
            assertEquals(NotABackup, aidokuProblem(plist(root)), "$root")
        }
    }

    @Test
    fun oneEmptyKnownTableIsEnough() = decoding {
        listOf("manga", "library", "chapters", "history", "trackItems", "categories", "sources").forEach { table ->
            val root = mapOf("date" to PlistDate(1.0), table to emptyList<Any>())
            assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(plist(root)), table)
            assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(json(root).encodeToByteArray()), table)
        }
    }

    @Test
    fun aKnownFieldOfAnotherTypeIsRefused() = decoding {
        val root = mapOf("date" to PlistDate(1.0), "manga" to emptyList<Any>())
        mapOf("history" to "x", "library" to mapOf("a" to 1), "chapters" to listOf("x"), "date" to "today").forEach { (field, value) ->
            listOf(plist(root + (field to value)), json(root + (field to value)).encodeToByteArray()).forEach { bytes ->
                assertEquals(FieldFault.WrongType, assertIs<InvalidField>(aidokuProblem(bytes), field).fault, field)
            }
        }
    }

    @Test
    fun onlyVersionZeroPropertyListsAreRead() = decoding {
        val whole = plist(sample)
        listOf("01", "10", "99").forEach { version ->
            assertEquals(UnsupportedPropertyListVersion, aidokuProblem("bplist$version".encodeToByteArray() + whole.drop(8)))
        }
        listOf("bplist", "bplist0", "bplistAB", "bplist-1", "BPLIST00").forEach { start ->
            assertEquals(NotABackup, aidokuProblem(start.encodeToByteArray()), start)
        }
        assertEquals(MalformedDocument(DocumentFault.Structure), aidokuProblem("bplist00".encodeToByteArray()))
    }

    @Test
    fun everyCutIsRefusedAsDamage() = decoding {
        val binary = plist(sample)
        val text = json(sample).encodeToByteArray()
        listOf(binary, text).forEach { assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(it)) }
        for (length in 8 until binary.size) assertIs<MalformedDocument>(aidokuProblem(binary.copyOf(length)), "Prefix of $length bytes")
        for (length in 1 until text.size) assertEquals(MalformedDocument(DocumentFault.Truncated), aidokuProblem(text.copyOf(length)), "Prefix of $length bytes")
    }

    @Test
    fun valuesMayFallAcrossReads() = decoding {
        listOf(plist(sample), json(sample).encodeToByteArray()).forEach { bytes ->
            val whole = aidoku(bytes)
            val split = assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(bytes, step = 1))
            assertEquals(whole.snapshot, split.snapshot)
            assertEquals(whole.report.losses, split.report.losses)
        }
    }

    /** Encoded by macOS's `plutil`, so the reader isn't checked only against [plist]. It has unsigned one- and two-byte integers. */
    @Test
    fun aDocumentFromAppleIsRead() = decoding {
        val encoded = listOf(
            "62706c6973743030d301020304050654646174655776657273696f6e57686973746f727933406fe0000000000055302e392e",
            "31a107d708090a0b0c0d0e0f10111213141559636861707465724964576d616e6761496458736f7572636549645864617465",
            "5265616455746f74616c5870726f677265737359636f6d706c657465646400630061006600e9516d5173333ff00000000000",
            "0011ffff10ff09080f141c242d3335444e565f686e77818a8c8e979a9c000000000000010100000000000000160000000000",
            "000000000000000000009d",
        ).joinToString("")
        val row = aidoku(encoded.hexToByteArray()).snapshot.history!!.single()
        assertEquals("caf\u00E9", row.chapterKey)
        assertEquals(ImportedPage(255, PageBase.Unknown), row.progress)
        assertEquals(65_535, row.total)
        assertEquals(978_307_201_000, row.lastReadAt.epochMilliseconds)
    }

    @Test
    fun aDamagedPropertyListIsRefused() = decoding {
        val root = container(0xD0, 2, listOf(1, 3, 2, 4))
        val rest = listOf(scalar("date"), scalar(PlistDate(1.0)), scalar("manga"), container(0xA0, 0, emptyList()))
        val objects = listOf(root) + rest
        assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(plistOf(objects)))
        listOf(
            plistOf(objects, count = 0),
            plistOf(objects, count = 6),
            plistOf(objects, count = Long.MAX_VALUE),
            plistOf(objects, count = -1),
            plistOf(objects, root = 5),
            plistOf(objects, root = -1),
            plistOf(objects, offsetBytes = 0),
            plistOf(objects, offsetBytes = 9),
            plistOf(objects, referenceBytes = 0),
            plistOf(objects, referenceBytes = 9),
            plistOf(listOf(container(0xD0, 2, listOf(1, 3, 2, 9))) + rest),
            plistOf(listOf(container(0xD0, 14, listOf(1, 3, 2, 4))) + rest),
            plistOf(objects).also { it[it.size - 1] = 0 },
        ).forEachIndexed { index, bytes -> assertEquals(MalformedDocument(DocumentFault.Structure), aidokuProblem(bytes), "Case $index") }
    }

    @Test
    fun propertyListKeysAreUniqueText() = decoding {
        val known = arrayOf<Pair<Any, Any>>("manga" to emptyList<Any>(), "date" to PlistDate(1.0))
        assertEquals(MalformedDocument(DocumentFault.RepeatedKey), aidokuProblem(plist(PlistPairs(*known, "date" to PlistDate(1.0)))))
        assertEquals(MalformedDocument(DocumentFault.BadKey), aidokuProblem(plist(PlistPairs(*known, 1 to "x"))))
        val lone = byteArrayOf(0x61, 0xD8.toByte(), 0)
        val objects = listOf(container(0xD0, 3, listOf(1, 3, 5, 2, 4, 6)), scalar("date"), scalar(PlistDate(1.0)), scalar("name"), lone, scalar("manga"), container(0xA0, 0, emptyList()))
        assertEquals(MalformedDocument(DocumentFault.BadText), aidokuProblem(plistOf(objects)))
    }

    @Test
    fun aContainerThatHoldsItselfEnds() = decoding {
        // The root's "manga" is an array that holds only itself.
        val objects = listOf(container(0xD0, 2, listOf(1, 3, 2, 4)), scalar("date"), scalar(PlistDate(1.0)), scalar("manga"), container(0xA0, 1, listOf(4)))
        assertEquals(InvalidField("backup", "manga", FieldFault.WrongType), aidokuProblem(plistOf(objects)))
        // The same array under a name Aidoku doesn't have is counted without being entered.
        val unknown = listOf(container(0xD0, 3, listOf(1, 3, 5, 2, 4, 6))) + objects.subList(1, 3) + listOf(scalar("other"), objects[4], scalar("manga"), container(0xA0, 0, emptyList()))
        assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(plistOf(unknown)))
    }

    @Test
    fun oneObjectUsedManyTimesCountsEachTime() = decoding {
        val root = container(0xD0, 2, listOf(1, 3, 2, 4))
        val references = List(1_000) { 5 }
        val row = mapOf("id" to "c", "mangaId" to "m", "sourceId" to "s", "lang" to "en", "sourceOrder" to 0).toList()
        val keys = List(row.size) { 6 + it }
        val values = List(row.size) { 6 + row.size + it }
        val objects = listOf(root, scalar("date"), scalar(PlistDate(1.0)), scalar("chapters"), container(0xA0, references.size, references), container(0xD0, row.size, keys + values)) +
            row.map { scalar(it.first) } + row.map { scalar(it.second) }
        val bytes = plistOf(objects)
        assertEquals(TooManyRecords(999), aidokuProblem(bytes, BackupLimits(maxRecords = 999)))
        assertEquals(1_000, (decodeAidoku(bytes) as BackupDecoding.AidokuDecoded).snapshot.chapters!!.size)
    }

    /** An object's keys are kept until it ends, so they count while it is read and not only at its end. */
    @Test
    fun anObjectWithEndlessKeysIsRefusedWhileItIsRead() = decoding {
        val keys = (1..1_000).joinToString(",") { "\"$it\":1" }
        assertEquals(TooManyRecords(99), aidokuProblem("""{"date":1,"manga":[],"x":{$keys,damaged""".encodeToByteArray(), BackupLimits(maxRecords = 99)))
        assertEquals(TooManyRecords(99), aidokuProblem(plist(backup("manga" to emptyList<Any>()) + (1..1_000).associate { "$it" to 1 }), BackupLimits(maxRecords = 99)))
    }

    /** One long text can be the key of every record, and each use has to be compared. */
    @Test
    fun longTextCountsEachTimeItIsAnIdentity() = decoding {
        val long = "k".repeat(200 * 1024)
        val rows = listOf("manga" to (mangaRow("book") + ("id" to long)), "trackItems" to (trackerRow("t") + ("id" to " ".repeat(long.length))), "trackItems" to (trackerRow("t") + ("trackerId" to long)))
        for ((table, row) in rows) {
            val first = 6
            val references = row.keys.indices.map { first + it } + row.keys.indices.map { first + row.size + it }
            val objects = listOf(container(0xD0, 2, listOf(1, 3, 2, 4)), scalar("date"), scalar(PlistDate(1.0)), scalar(table), container(0xA0, 100, List(100) { 5 }), container(0xD0, row.size, references)) +
                row.keys.map(::scalar) + row.values.map(::scalar)
            assertEquals(TooManyRecords(10_000), aidokuProblem(plistOf(objects), BackupLimits(maxRecords = 10_000)), row.keys.toString())
            assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(plistOf(objects)))
        }
    }

    /** Sorting a long run of marks takes a platform's normalizer quadratic time, which nothing can cancel. */
    @Test
    fun anIdentityWithAnEndlessRunOfMarksIsRefused() = decoding {
        val marks = "\u0315\u0301"
        for (bytes in listOf<(Any) -> ByteArray>(::plist, { json(it).encodeToByteArray() })) {
            // Stored as two marks each, surrogate pairs, and marks that some platforms are too old to know.
            for (run in listOf(marks.repeat(60), "\u0F73".repeat(120), "\uD834\uDD65".repeat(101), "\u0315\u0897".repeat(60), "\u0315\u0899".repeat(60))) for (letter in listOf("e", "\u00E9")) {
                assertEquals(MalformedDocument(DocumentFault.BadText), aidokuProblem(bytes(backup("manga" to listOf(mangaRow(letter + run))))))
            }
            val fine = listOf("e" + marks.repeat(20), "\uD83D\uDCD6".repeat(400), "\u0E01\u0E34".repeat(5_000))
            assertEquals(fine.indices.toList(), assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(bytes(backup("manga" to fine.map { mangaRow(it) })))).eligible(BackupGroup.Manga))
        }
    }

    @Test
    fun aNumberTooLargeForItsFieldIsRefused() = decoding {
        for (field in listOf("chapter", "volume")) for (number in listOf(1e40, -1e40)) {
            val root = backup("chapters" to listOf(chapterRow("c", more = arrayOf(field to number))))
            for (bytes in listOf(plist(root), json(root).encodeToByteArray())) assertEquals(MalformedDocument(DocumentFault.BadNumber), aidokuProblem(bytes), "$field $number")
        }
    }

    /** With eight bytes, an offset or reference can be negative or past any array. */
    @Test
    fun theWidestOffsetsAndReferencesAreChecked() = decoding {
        fun wide(value: Long) = ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }
        val contents = listOf(byteArrayOf(0xD2.toByte()) + listOf(1L, 3, 2, 4).map(::wide).reduce(ByteArray::plus), scalar("date"), scalar(PlistDate(1.0)), scalar("manga"), byteArrayOf(0xA0.toByte()))
        var document = "bplist00".encodeToByteArray()
        val offsets = contents.map { encoded -> document.size.toLong().also { document += encoded } }
        val table = document.size
        document += offsets.map(::wide).reduce(ByteArray::plus) + ByteArray(6) + byteArrayOf(8, 8) + wide(contents.size.toLong()) + wide(0) + wide(table.toLong())
        assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(document))
        for (position in listOf(9, 25, table, table + 8, table + 32)) for (bit in listOf(0x80, 0x40, 0x01)) {
            val damaged = document.copyOf().also { it[position] = (it[position].toInt() xor bit).toByte() }
            assertEquals(MalformedDocument(DocumentFault.Structure), aidokuProblem(damaged), "Byte $position")
        }
    }

    /** Objects that start inside one another would decode into far more text than the file holds. */
    @Test
    fun overlappingTextIsRefused() = decoding {
        val text = 40_000
        val shared = byteArrayOf(0x5F, 0x12) + ByteArray(4) { (text ushr (24 - 8 * it)).toByte() } + ByteArray(text) { 'a'.code.toByte() }
        fun file(uses: Int): ByteArray {
            val root = container(0xD0, 2, listOf(1, 3, 2, 4))
            val objects = listOf(root, scalar("date"), scalar(PlistDate(1.0)), scalar("sources"), container(0xA0, uses, List(uses) { 5 + it })) + List(uses) { if (it == 0) shared else byteArrayOf(0) }
            val bytes = plistOf(objects)
            val table = bytes.size - 32 - 4 * objects.size
            for (use in 1 until uses) bytes.copyInto(bytes, table + 4 * (5 + use), table + 4 * 5, table + 4 * 6)
            return bytes
        }
        assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(file(1)))
        assertEquals(MalformedDocument(DocumentFault.Structure), aidokuProblem(file(50)))
    }

    /** "Aa" and "BB" have one hash, so these keys meet wherever text is looked up by it. */
    @Test
    fun keysWithOneHashStayApartAndFast() = decoding {
        val keys = List(1 shl 14) { bits -> (0 until 14).joinToString("") { if (bits shr it and 1 == 0) "Aa" else "BB" } }
        assertEquals(1, keys.map { it.hashCode() }.toSet().size)
        val text = json(backup("manga" to keys.map { mangaRow(it) }, "chapters" to keys.map { chapterRow("c", it) })).encodeToByteArray()
        val result = assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(text))
        assertEquals(keys, result.snapshot.manga!!.map { it.key.key })
        assertEquals(keys.size, result.eligible(BackupGroup.Chapters).size)
        assertEquals(emptyList(), result.report.ambiguities)
    }

    /** The Kelvin sign is canonically the letter K, so text that is only ASCII can still have another spelling. */
    @Test
    fun plainLettersMatchTheirOtherSpelling() = decoding {
        val result = aidoku(backup("manga" to listOf(mangaRow("K"), mangaRow("\u212A"), mangaRow("k"))))
        assertEquals(listOf(listOf(0, 1)), result.report.ambiguities.map { it.positions })
        assertEquals(AmbiguityKind.SameCanonicalKey, result.report.ambiguities.single().kind)
    }

    @Test
    fun limitsApplyToBothContainers() = decoding {
        listOf(plist(sample), json(sample).encodeToByteArray()).forEach { bytes ->
            val size = bytes.size.toLong()
            assertIs<BackupDecoding.AidokuDecoded>(decodeAidoku(bytes, BackupLimits(maxInflatedBytes = size)))
            assertEquals(InflatedTooLarge(size - 1), aidokuProblem(bytes, BackupLimits(maxInflatedBytes = size - 1)))
            assertEquals(TooManySeries(0), aidokuProblem(bytes, BackupLimits(maxSeries = 0)))
        }
        // Only the ID is over the limit, so the result doesn't depend on the order fields are read in.
        val long = backup("manga" to listOf(mangaRow("k".repeat(13)) + ("title" to "T")), settings = null)
        listOf(plist(long), json(long).encodeToByteArray()).forEach {
            assertEquals(InvalidField("manga", "id", FieldFault.TextTooLong), aidokuProblem(it, BackupLimits(maxTextBytes = 12)))
        }
    }

    @Test
    fun cancellationWhileReadingIsThrown() = decoding {
        listOf(plist(sample), json(sample).encodeToByteArray()).forEach { bytes ->
            lateinit var job: kotlinx.coroutines.Deferred<BackupDecoding>
            job = async(start = CoroutineStart.LAZY) { aidokuDecoder().decode(ByteInput(bytes, step = 16) { if (it == 2) job.cancel() }) }
            assertFailsWith<CancellationException> { job.await() }
        }
    }

    /** Parsing a property list and reviewing the records do no I/O, so they must check for themselves. */
    @Test
    fun cancellationAfterTheLastReadIsThrown() = decoding {
        listOf(plist(sample), json(sample).encodeToByteArray()).forEach { bytes ->
            var checksAfterEnd = 0
            fun decodeCancellingAt(check: Int?) {
                val input = ByteInput(bytes)
                checksAfterEnd = 0
                aidokuDecoder().decode(input) {
                    if (input.position == bytes.size && ++checksAfterEnd == check) throw CancellationException("stop")
                }
            }
            decodeCancellingAt(null)
            val total = checksAfterEnd
            assertTrue(total >= 4, "Each of the four records is checked, and $total checks ran")
            for (check in 1..total) assertFailsWith<CancellationException> { decodeCancellingAt(check) }
        }
    }
}
