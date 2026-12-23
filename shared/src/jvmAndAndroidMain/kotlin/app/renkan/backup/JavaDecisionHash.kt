package app.renkan.backup

import app.renkan.activation.Sha256
import app.renkan.activation.result
import java.security.MessageDigest

internal class JavaDecisionHash : DecisionHash {
    private val sha256 = MessageDigest.getInstance("SHA-256")

    override fun add(bytes: ByteArray) = sha256.update(bytes)

    override fun add(bytes: ByteArray, offset: Int, length: Int) = sha256.update(bytes, offset, length)

    override fun finish(): Sha256 = sha256.result()
}
