package app.renkan.backup

import kotlin.test.Test
import kotlin.test.assertEquals

class JavaDecisionHashTest {
    @Test
    fun itIsTheSha256OfAllAddedBytes() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", JavaDecisionHash().apply { add("a".encodeToByteArray()); add("bc".encodeToByteArray()) }.finish().hex)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", JavaDecisionHash().finish().hex)
    }
}
