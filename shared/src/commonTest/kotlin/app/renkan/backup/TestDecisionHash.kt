package app.renkan.backup

import app.renkan.activation.Sha256

/** Tells byte sequences apart on every platform of the tests. It is no SHA-256. */
internal class TestDecisionHash : DecisionHash {
    private val parts = LongArray(4) { 0x4F1BBCDCBFA53E0BL * (it + 1) }
    private val written = ArrayList<Byte>()

    val hex: String get() = written.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    override fun add(bytes: ByteArray) {
        for (byte in bytes) {
            written.add(byte)
            for (i in parts.indices) parts[i] = ((parts[i] xor byte.toLong()) * 1099511628211L).rotateLeft(i + 7)
        }
    }

    override fun finish() = Sha256(parts.joinToString("") { it.toULong().toString(16).padStart(16, '0') })
}
