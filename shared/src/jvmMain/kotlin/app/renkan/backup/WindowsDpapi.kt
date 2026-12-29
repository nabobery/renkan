package app.renkan.backup

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary

/** Encrypts bytes so that only the signed-in user of this machine can decrypt them. */
internal interface Dpapi {
    val available: Boolean
    fun protect(plain: ByteArray): ByteArray
    fun unprotect(sealed: ByteArray): ByteArray
}

/** DPAPI for the signed-in user, sealing with extra [entropy] that unsealing must give again. */
internal interface DataProtection {
    val available: Boolean

    @Throws(DpapiFailure::class)
    fun protect(plain: ByteArray, entropy: ByteArray): ByteArray

    @Throws(DpapiFailure::class)
    fun unprotect(sealed: ByteArray, entropy: ByteArray): ByteArray
}

/** A DPAPI call failed with Windows' error [code], or [UNAVAILABLE] when it could not be made. */
internal class DpapiFailure(val code: Int) : Exception() {
    companion object {
        const val UNAVAILABLE = -1
    }
}

private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
private val entropy = "Renkan scheduled backup recovery secret".encodeToByteArray()

@Structure.FieldOrder("cbData", "pbData")
internal class DataBlob : Structure() {
    @JvmField var cbData: Int = 0
    @JvmField var pbData: Pointer? = null
}

@Suppress("FunctionName")
private interface Crypt32 : StdCallLibrary {
    fun CryptProtectData(input: DataBlob, description: WString?, entropy: DataBlob?, reserved: Pointer?, prompt: Pointer?, flags: Int, output: DataBlob): Boolean
    fun CryptUnprotectData(input: DataBlob, description: Pointer?, entropy: DataBlob?, reserved: Pointer?, prompt: Pointer?, flags: Int, output: DataBlob): Boolean
}

@Suppress("FunctionName")
private interface LocalMemory : StdCallLibrary {
    fun LocalFree(memory: Pointer?): Pointer?
}

/**
 * DPAPI with the current user's scope, without the machine-wide flag and with prompts forbidden, through the Java
 * Native Access library the desktop already uses. Windows ties the key to the user's sign-in.
 */
internal object WindowsDataProtection : DataProtection {
    private val crypt32 by lazy { Native.load("crypt32", Crypt32::class.java) }
    private val kernel32 by lazy { Native.load("kernel32", LocalMemory::class.java) }

    override val available: Boolean by lazy {
        System.getProperty("os.name").orEmpty().startsWith("Windows") && try {
            crypt32
            kernel32
            true
        } catch (_: LinkageError) {
            false
        }
    }

    override fun protect(plain: ByteArray, entropy: ByteArray) = call(plain, entropy) { input, extra, output ->
        crypt32.CryptProtectData(input, null, extra, null, null, CRYPTPROTECT_UI_FORBIDDEN, output)
    }

    override fun unprotect(sealed: ByteArray, entropy: ByteArray) = call(sealed, entropy) { input, extra, output ->
        crypt32.CryptUnprotectData(input, null, extra, null, null, CRYPTPROTECT_UI_FORBIDDEN, output)
    }

    private fun call(bytes: ByteArray, entropy: ByteArray, function: (DataBlob, DataBlob, DataBlob) -> Boolean): ByteArray {
        if (!available || bytes.isEmpty()) throw DpapiFailure(DpapiFailure.UNAVAILABLE)
        val inputMemory = Memory(bytes.size.toLong()).apply { write(0, bytes, 0, bytes.size) }
        val entropyMemory = Memory(entropy.size.toLong()).apply { write(0, entropy, 0, entropy.size) }
        val input = DataBlob().apply { cbData = bytes.size; pbData = inputMemory }
        val extra = DataBlob().apply { cbData = entropy.size; pbData = entropyMemory }
        val output = DataBlob()
        try {
            if (!function(input, extra, output)) throw DpapiFailure(Native.getLastError())
            output.read()
            val result = output.pbData ?: throw DpapiFailure(DpapiFailure.UNAVAILABLE)
            try {
                return result.getByteArray(0, output.cbData)
            } finally {
                result.setMemory(0, output.cbData.toLong(), 0)
                kernel32.LocalFree(result)
            }
        } catch (_: LinkageError) {
            throw DpapiFailure(DpapiFailure.UNAVAILABLE)
        } finally {
            inputMemory.clear()
            entropyMemory.close()
            inputMemory.close()
        }
    }
}

/** DPAPI for scheduled backups' recovery secrets, with their own entropy. */
internal object WindowsDpapi : Dpapi {
    override val available: Boolean get() = WindowsDataProtection.available

    override fun protect(plain: ByteArray) = sealing { WindowsDataProtection.protect(plain, entropy) }

    override fun unprotect(sealed: ByteArray) = sealing { WindowsDataProtection.unprotect(sealed, entropy) }

    private inline fun sealing(call: () -> ByteArray): ByteArray = try {
        call()
    } catch (_: DpapiFailure) {
        throw SecretStoreFailed()
    }
}
