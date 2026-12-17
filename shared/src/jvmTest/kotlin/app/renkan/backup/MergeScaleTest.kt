package app.renkan.backup

import app.renkan.library.storage.ImportRecord
import kotlin.test.Test
import kotlin.test.assertEquals

class MergeScaleTest {
    @Test
    fun manySpellingsOfOneNameDoNotMultiply() = decoding {
        fun spelling(at: Int) = "abcdefghijklmn".mapIndexed { bit, c -> if (at and (1 shl bit) != 0) c.uppercaseChar() else c }.joinToString("")
        val count = 10_000
        val contents = komikku { for (at in 0 until count) category(spelling(at), at.toLong()) }
        val library = FakeLibrary(baselines = (0 until count).map { baseline("$it", null, spelling(it + 1)) })
        val plan = MergePlan(contents.compareWith(library), consenting(K))
        assertEquals(mapOf(MergeOutcome.KeptLocal to count - 1, MergeOutcome.NeedsChoice to 1), plan.of(ImportRecord.Category))
    }
}
