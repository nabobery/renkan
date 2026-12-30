package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduledIntegrationGuardTest {
    @Test
    fun absentArgumentSkipsAllWork() {
        assertNull(scheduledIntegrationRequest(null))
    }

    @Test
    fun acceptsOnlyExplicitStagesAndItsOwnFolderPrefix() {
        assertEquals(IntegrationRequest(IntegrationStage.Fill, "RenkanIntegration-A1"), scheduledIntegrationRequest("fill:RenkanIntegration-A1"))
        assertEquals(IntegrationRequest(IntegrationStage.Resume, "RenkanIntegration-B"), scheduledIntegrationRequest("resume:RenkanIntegration-B"))
        assertEquals(IntegrationRequest(IntegrationStage.Abandon, "RenkanIntegration-C"), scheduledIntegrationRequest("abandon:RenkanIntegration-C"))
        val refused = listOf(
            "", "fill", "Fill:RenkanIntegration-A", "run:RenkanIntegration-A", "fill:RenkanTrial-A", "fill:RenkanCopyTest-A",
            "fill:RenkanIntegration-", "fill:RenkanIntegration-A/..", "fill:RenkanIntegration-A%2FB", "fill:RenkanIntegration-A\n",
            "fill:Documents", "fill:RenkanIntegration-" + "A".repeat(33), "fill:RenkanIntegration-A:extra",
        )
        for (argument in refused) {
            assertFailsWith<IllegalArgumentException>(argument) { scheduledIntegrationRequest(argument) }
        }
    }

    @Test
    fun touchesOnlyDocumentsThisTrialCreated() {
        val folder = IntegrationFolder()
        folder.checkContents(emptySet())
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("existing")) }
        folder.created("first")
        assertFailsWith<IllegalStateException> { folder.created("first") }
        assertFailsWith<IllegalArgumentException> { folder.created("") }
        assertFailsWith<IllegalArgumentException> { folder.created("a\nb") }
        folder.created("second")
        folder.checkContents(setOf("second", "first"))
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("first")) }
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("first", "second", "unknown")) }
        assertEquals("second", folder.requireCreated("second"))
        assertFailsWith<IllegalStateException> { folder.requireCreated("unknown") }
        assertEquals(listOf("first", "second"), folder.documents)
    }

    @Test
    fun acceptsOnlyThePersonRemovingTheOldestCopyOnce() {
        val folder = IntegrationFolder.load(IntegrationFolder(listOf("one", "two", "three")).save())
        assertEquals(listOf("one", "two", "three"), folder.documents)
        assertFalse(folder.oldestRemoved(setOf("one", "two", "three")))
        assertNull(folder.removed)
        for (changed in listOf(setOf("two"), setOf("one", "three"), setOf("two", "three", "other"), emptySet())) {
            assertFailsWith<IllegalStateException> { IntegrationFolder(listOf("one", "two", "three")).oldestRemoved(changed) }
        }
        assertTrue(folder.oldestRemoved(setOf("two", "three")))
        assertEquals("one", folder.removed)
        folder.checkContents(setOf("two", "three"))
        assertFailsWith<IllegalStateException> { folder.checkContents(setOf("one", "two", "three")) }
        assertFailsWith<IllegalStateException> { folder.requireCreated("one") }
        assertFailsWith<IllegalStateException> { folder.oldestRemoved(setOf("three")) }
        assertFailsWith<IllegalStateException> { IntegrationFolder().oldestRemoved(setOf("one")) }
        folder.created("four")
        folder.checkContents(setOf("two", "three", "four"))
    }

    @Test
    fun loadingRefusesAnEmptyOrDamagedManifest() {
        assertFailsWith<IllegalArgumentException> { IntegrationFolder.load("") }
        assertFailsWith<IllegalStateException> { IntegrationFolder.load("one\none") }
    }
}
