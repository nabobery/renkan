package app.renkan.source

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a source that the key store kept from starting tells the person, by why the store could not answer. */
class KeyStoreProblemTest {
    @Test
    fun eachReasonHasItsOwnProblemAndGuidance() {
        val said = mapOf(
            KeyStoreProblem.Locked to "Unlock it",
            KeyStoreProblem.Denied to "same user account",
            KeyStoreProblem.Unavailable to "can't be used",
            KeyStoreProblem.Unreadable to "password was reset",
        )
        assertEquals(KeyStoreProblem.entries.toSet(), said.keys)
        assertEquals(KeyStoreProblem.entries.size, KeyStoreProblem.entries.map { it.sourceProblem }.toSet().size)
        for ((problem, text) in said) {
            val explanation = problem.sourceProblem.explanation()
            assertTrue("key store" in explanation && text in explanation, explanation)
            assertFalse("extension" in explanation, explanation)
            assertFalse("settings" in explanation, explanation)
            if (problem != KeyStoreProblem.Locked) assertFalse("Unlock" in explanation, explanation)
            assertEquals(problem, SourceFailure(problem.sourceProblem).keyStoreProblem())
        }
        assertEquals(null, SourceFailure(SourceProblem.Unavailable).keyStoreProblem())
    }

    @Test
    fun noExtensionCanSayThatTheKeyStoreFailed() {
        for (problem in KeyStoreProblem.entries) {
            val sent = ByteArrayOutputStream().also { FramedOutput(it).fail(SourceFailure(problem.sourceProblem)) }.toByteArray()
            val read = assertFailsWith<SourceFailure>(problem.name) { FramedInput(sent.inputStream()).readBytes() }
            assertEquals(SourceProblem.Failed, read.problem, problem.name)
            assertNull(read.keyStoreProblem(), problem.name)
        }
    }
}
