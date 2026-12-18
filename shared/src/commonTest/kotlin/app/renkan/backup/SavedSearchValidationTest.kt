package app.renkan.backup

import app.renkan.catalog.ProtoWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

private val searches = PreviewGroup.SavedSearches

internal fun ProtoWriter.generatedSearch(
    key: Long? = null,
    query: String? = null,
    filters: String? = null,
    unknown: Boolean = false,
    name: String = "Synthetic",
) = message(600) {
    text(1, name)
    query?.let { text(2, it) }
    filters?.let { text(3, it) }
    key?.let { varint(4, it) }
    if (unknown) varint(99, 1)
}

internal suspend fun admitted(fields: Fields): List<ValidatedSearch> =
    RestoreDecisions(androidContents(decoded(fields = fields)), setOf(searches)).selectedSearches()

class SavedSearchValidationTest {
    @Test
    fun oversizedMemberNamesAreUnknownKeysButOversizedValuesAreUnstorable() = decoding {
        val long = "a".repeat(257)
        val contents = androidContents(decoded {
            generatedSearch(filters = """[{"$long":0}]""")
            generatedSearch(filters = """[{"name":"$long"}]""")
        })
        val decisions = RestoreDecisions(contents, setOf(searches))
        assertEquals(Omission.Unsupported, decisions.savedSearch(0))
        assertEquals(Omission.Unstorable, decisions.savedSearch(1))
    }

    @Test
    fun onlyEquivalentAdmittedCopiesAreRepeated() = decoding {
        val inputs = listOf<Fields>(
            { generatedSearch(unknown = true) },
            { generatedSearch() },
            { generatedSearch(0) },
            { generatedSearch(query = "") },
            { generatedSearch(filters = "") },
            { generatedSearch(filters = "[]") },
            { generatedSearch(filters = "[ ]") },
            { generatedSearch(query = " x ") },
            { generatedSearch(query = "x") },
            { generatedSearch(name = " ") },
            { generatedSearch() },
            { generatedSearch(0) },
        )
        for (order in listOf(inputs, inputs.reversed())) {
            val contents = androidContents(decoded(step = 1) { order.forEach { it.invoke(this) } })
            val choices = setOf(searches)
            val decisions = RestoreDecisions(contents, choices)
            val facts = decisions.selectedSearches()
            val shown = previewOf(contents, PreviewSelection(choices), emptyList())
            assertFalse(shown.hasFreshContent)
            val expected = mapOf(Omission.Unsupported to 1, Omission.Repeated to 2, Omission.Unstorable to 1)
            assertEquals(RecordCount(12, 8, expected), shown.groups.single { it.group == searches }.count)
            assertEquals(8, facts.size)
            assertTrue(facts.all { it.sourceKey == "0" })
            assertTrue(facts.single { it.sourceWritten }.let { it.query == null && it.filters == null })
            assertTrue(facts.filterNot { it.sourceWritten }.map { it.query to it.filters }.toSet() ==
                setOf(null to null, "" to null, null to "", null to "[]", null to "[ ]", " x " to null, "x" to null))
            assertTrue(RestoreDecisions(contents, emptySet()).selectedSearches().isEmpty())
        }
    }

    @Test
    fun labelProblemsDoNotEraseSignedKeysAndEarlyRecordsExcludeSearches() = decoding {
        val fields: Fields = {
            source(Long.MIN_VALUE, "A")
            source(Long.MIN_VALUE, "A")
            source(Long.MAX_VALUE, null)
            generatedSearch(Long.MIN_VALUE)
            generatedSearch(Long.MAX_VALUE)
            generatedSearch(1)
        }
        assertTrue(admitted(fields).map { it.sourceKey }.toSet() ==
            setOf(Long.MIN_VALUE.toString(), Long.MAX_VALUE.toString(), "1"))
        for (early in earlyFiles(atRoot = fields).values) {
            val contents = androidContents(decoded(AndroidBackupApp.Komikku, fields = early))
            val decisions = RestoreDecisions(contents, setOf(searches))
            assertTrue((0..2).all { decisions.savedSearch(it) == Omission.Unsupported })
        }
    }

    @Test
    fun everyGroupSubsetCountsTheSameRowsAcrossPages() = decoding {
        val contents = androidContents(decoded {
            series(1, "generated") { varint(17, 88) }
            category("Available", 9)
            generatedSearch()
            generatedSearch()
            generatedSearch(filters = " ")
        })
        val supported = SupportedGroups.toList()
        assertEquals(5, supported.size)
        repeat(1 shl supported.size) { mask ->
            val groups = supported.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
            val decisions = RestoreDecisions(contents, groups)
            val expected = if (searches in groups) {
                RecordCount(3, 1, mapOf(Omission.Repeated to 1, Omission.Unsupported to 1))
            } else RecordCount(3, 0, mapOf(Omission.NotSelected to 3))
            for (page in listOf(0, 1)) {
                val shown = previewOf(contents, PreviewSelection(groups, page), emptyList())
                assertEquals(expected, shown.groups.single { it.group == searches }.count)
                assertEquals(expected.included, decisions.selectedSearches().size)
                assertEquals(PreviewGroup.Categories in groups, shown.hasFreshContent)
            }
        }
    }

    @Test
    fun exactTypeLastRepresentationSurvivesButOneInvalidChildRejectsTheSearch() = decoding {
        val nameMap = """{"name":"java.lang.String"}"""
        val separator = """{"name":"","_cmaps":$nameMap,"_type":"SEPARATOR"}"""
        fun group(child: String) = """{"state":[$child],"name":"","_cmaps":$nameMap,"_type":"GROUP"}"""
        val atLimit = "[" + group(group(separator)) + "]"
        val bad = listOf(
            "[" + group(group(group(separator))) + "]",
            "[" + group("null") + "]",
            "[" + group(separator.replace("SEPARATOR", "TEXT")) + "]",
            "[" + group(separator.replace("SEPARATOR", "AUTOCOMPLETE")) + "]",
            "[" + separator.replace(nameMap, """{"name":"java.lang.String","na\u006de":"java.lang.String"}""") + "]",
            "[" + separator.replace("java.lang.String", "unrecognized") + "]",
            atLimit + "[]",
        )
        val contents = androidContents(decoded {
            generatedSearch(filters = atLimit)
            bad.forEach { generatedSearch(filters = it) }
            generatedSearch(filters = "[" + separator.replace("\"\"", "\"\\u0000\"") + "]")
        })
        val decisions = RestoreDecisions(contents, setOf(searches))
        assertTrue(decisions.selectedSearches().single().filters == atLimit)
        assertTrue((1..bad.size).all { decisions.savedSearch(it) == Omission.Unsupported })
        assertEquals(Omission.Unstorable, decisions.savedSearch(bad.size + 1))
    }

    @Test
    fun onlyKnownShapesAndMappingsAreAdmitted() = decoding {
        fun node(kind: String, extra: String = "", mapping: String? = null): String {
            val stateClass = mapping?.let { ""","state":"java.lang.$it"""" }.orEmpty()
            return """{"name":"","_type":"$kind","_cmaps":{"name":"java.lang.String"$stateClass}$extra}"""
        }
        fun state(value: String) = ""","state":$value"""
        fun options(value: String) = ""","values":["","b"]""" + state(value)
        val sort = """{"ascending":false,"index":1}"""
        val allowed = listOf(
            node("GROUP", state("[]")), node("HEADER"), node("SEPARATOR"),
            node("CHECKBOX", state("\"true\""), "Boolean"), node("SELECT", options("\"0\""), "Integer"),
            node("SORT", options(sort)), node("SORT", ""","state":null,"values":[]"""),
        ) + (0..2).map { node("TRISTATE", state("\"$it\""), "Integer") }
        val unsupported = listOf(
            node("GROUP", state("[null]")), node("GROUP", state("[${node("HEADER")},${node("TEXT")}]")),
            node("HEADER", state("null")), node("SEPARATOR", mapping = "Integer"),
            node("CHECKBOX", state("true"), "Boolean"), node("CHECKBOX", state("\"true\""), "String"),
            node("TRISTATE", state("\"3\""), "Integer"), node("TRISTATE", state("0"), "Integer"),
            node("SELECT", options("\"01\""), "Integer"), node("SELECT", options("\"2\""), "Integer"),
            node("SORT", options(sort.replace("1", "2"))), node("SORT", options(sort.replace("1", "1.0"))),
            node("SORT", options(sort.replace("false", "0"))), node("SORT", options(sort.replace("1", "9223372036854775808"))),
            node("SORT", options(sort.replace("1", "1,\"index\":0"))), node("SORT", options(sort.replace("1", "1,\"other\":0"))),
            node("HEADER", ""","other":1"""), node("UNKNOWN"),
        )
        val contents = androidContents(decoded {
            (allowed + unsupported).forEach { generatedSearch(filters = "[$it]") }
        })
        val decisions = RestoreDecisions(contents, setOf(searches))
        assertTrue(decisions.selectedSearches().map { it.filters } == allowed.map { "[$it]" })
        assertTrue(unsupported.indices.all { decisions.savedSearch(allowed.size + it) == Omission.Unsupported })
    }

    @Test
    fun perSearchLimitsWithholdOneRecordAndNeverATruncatedFilter() = decoding {
        val header = """{"name":"","_type":"HEADER","_cmaps":{"name":"java.lang.String"}}"""
        fun headers(count: Int) = List(count) { header }.joinToString(",", "[", "]")
        fun options(count: Int) = """[{"name":"","_type":"SORT","_cmaps":{"name":"java.lang.String"},"state":null,"values":[${List(count) { "\"\"" }.joinToString(",")}]}]"""
        val contents = androidContents(decoded {
            for (extra in 0..1) {
                generatedSearch(name = "é".repeat(128) + "a".repeat(extra))
                generatedSearch(query = "界".repeat(341) + "a".repeat(1 + extra))
                generatedSearch(filters = "[" + " ".repeat(16382 + extra) + "]")
                generatedSearch(filters = headers(128 + extra))
                generatedSearch(filters = options(64 + extra))
            }
            generatedSearch(query = "a\u0000b")
            generatedSearch(name = "a\nb")
        })
        val decisions = RestoreDecisions(contents, setOf(searches))
        assertTrue((0..4).all { decisions.savedSearch(it) == null })
        assertTrue(listOf(5, 6, 7, 10, 11).all { decisions.savedSearch(it) == Omission.Unstorable })
        assertTrue(listOf(8, 9).all { decisions.savedSearch(it) == Omission.Unsupported })
    }

    @Test
    fun cancellationDuringValidationOrComparisonEscapes() = decoding {
        val snapshot = decoded { repeat(32) { generatedSearch((32 - it).toLong()) } }.snapshot
        for (stop in listOf(2, 66)) {
            var calls = 0
            assertFailsWith<CancellationException> {
                validateSavedSearches(snapshot, BackupLimits()) {
                    if (++calls == stop) throw CancellationException()
                }
            }
        }
    }

    @Test
    fun searchOnlySourcesAreNeverDisplayLabels() = decoding {
        val contents = androidContents(decoded {
            source(1, "Private")
            source(2, "Repeated")
            source(2, "Repeated")
            source(3, "  ")
            source(4, "Bad\u0000name")
            for (key in 1L..5L) generatedSearch(key)
        })
        assertTrue(contents.sourceLabels(setOf("1", "2", "3", "4", "5")) {} == mapOf("1" to "Private"))
        val preview = previewOf(contents, PreviewSelection(SupportedGroups), emptyList())
        assertTrue(preview.titles.rows.isEmpty())
        assertFalse("Private" in preview.toString())
        assertEquals(5, RestoreDecisions(contents, SupportedGroups).selectedSearches().size)
    }

    @Test
    fun selectedSearchesAreCountedIndividually() = decoding {
        val contents = androidContents(decoded {
            repeat(2) { message(600) { text(1, "Test") } }
            message(600) { text(1, "Test"); text(3, " ") }
            message(600) { text(1, "Test"); varint(4, 0) }
        })
        val preview = previewOf(contents, PreviewSelection(setOf(searches)), emptyList())
        assertEquals(RecordCount(4, 2, mapOf(Omission.Repeated to 1, Omission.Unsupported to 1)), preview.groups.single { it.group == searches }.count)
    }
}
