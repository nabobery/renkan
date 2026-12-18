package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RestoreBindingTest {
    @Test
    fun equallyCountedFilesCannotSupplyEachOthersPreview() = decoding {
        suspend fun file(note: String) = androidContents(decoded {
            series(7, "same") {
                text(3, "Same")
                text(110, note)
            }
        }, isSizeKnown = true)
        val left = file("left")
        val right = file("west")
        val selection = PreviewSelection(DefaultGroups)
        val a = RestoreBinding.issue(left, 5, selection, 2, emptyList())
        val b = RestoreBinding.issue(right, 5, selection, 2, emptyList())
        assertEquals(a.shown, b.shown)
        for ((binding, own, other) in listOf(Triple(a, left, right), Triple(b, right, left))) {
            val opposite = if (binding === a) b else a
            assertFalse(binding.accepts(other, binding.shown, 5, 2))
            assertFalse(binding.accepts(own, opposite.shown, 5, 2))
            assertFalse(binding.accepts(own, binding.shown.copy(), 5, 2))
            assertFalse(binding.accepts(own, binding.shown, 6, 2))
            assertFalse(binding.accepts(own, binding.shown, 5, 4))
            assertTrue(binding.accepts(own, binding.shown, 5, 2))
            var calls = 0
            suspend fun refuse(file: BackupContents, page: BackupState.Shown, revision: Long) {
                kotlin.test.assertFailsWith<PreviewRefusal> {
                    binding.prepare(file, page, 5, revision) { _, _, _ -> calls++; error("Unbound") }
                }
            }
            refuse(other, binding.shown, 2)
            refuse(own, opposite.shown, 2)
            refuse(own, binding.shown, 4)
            assertEquals(0, calls)
            val changed = runCatching { (binding.shown.preview.groups as MutableList).clear() }
            assertTrue(changed.isFailure)
        }
    }
}
