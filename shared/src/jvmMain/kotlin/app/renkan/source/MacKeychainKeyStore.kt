package app.renkan.source

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * Keeps the wrapping key as a generic password in the macOS keychain, under [SERVICE] and [account], which names this
 * install. Every call runs with keychain prompts turned off, so a locked keychain, or an item whose access list does not
 * name this build, answers [WrappingKeyLookup.Unavailable] instead of asking the person.
 */
internal class MacKeychainKeyStore(internal val account: String, private val calls: KeychainCalls = SecurityKeychain()) : WrappingKeyStore {
    override fun load(): WrappingKeyLookup {
        val answer = try {
            calls.find(SERVICE, account)
        } catch (_: LinkageError) {
            return WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
        }
        val password = answer.password
        try {
            return when {
                answer.status == ITEM_NOT_FOUND -> WrappingKeyLookup.Missing
                answer.status != SUCCESS -> WrappingKeyLookup.Unavailable(problemOf(answer.status))
                password == null || password.size != WrappingKeyLookup.KEY_BYTES -> WrappingKeyLookup.Missing
                else -> WrappingKeyLookup.Present(password)
            }
        } finally {
            password?.fill(0)
        }
    }

    override fun save(key: ByteArray) {
        val status = try {
            calls.add(SERVICE, account, key).let { added -> if (added == DUPLICATE_ITEM) calls.replace(SERVICE, account, key) else added }
        } catch (_: LinkageError) {
            throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
        }
        if (status != SUCCESS) throw SourceSecretsUnavailableException(if (status == ITEM_NOT_FOUND) KeyStoreProblem.Unavailable else problemOf(status))
    }

    internal companion object {
        const val SERVICE = "app.renkan.source-secrets"

        private const val SUCCESS = 0
        private const val ITEM_NOT_FOUND = -25300
        private const val DUPLICATE_ITEM = -25299

        /** Statuses that say the keychain is locked, or could only be read by asking the person. */
        private val LOCKED = setOf(
            -25308, // errSecInteractionNotAllowed
            -25315, // errSecInteractionRequired
            -25316, // errSecDataNotAvailable
            -67869, // errSecDatabaseLocked
        )

        /** Statuses that say the person, an access list or the system refused this app. */
        private val DENIED = setOf(
            -25293, // errSecAuthFailed
            -128, // errSecUserCanceled
            -25243, // errSecNoAccessForItem
            -60005, // errAuthorizationDenied
            -60006, // errAuthorizationCanceled
            -34018, // errSecMissingEntitlement
            -61, // errSecWrPerm
        )

        /** Why a status other than success or a missing item kept the keychain from answering. */
        fun problemOf(status: Int): KeyStoreProblem = when (status) {
            in LOCKED -> KeyStoreProblem.Locked
            in DENIED -> KeyStoreProblem.Denied
            else -> KeyStoreProblem.Unavailable
        }
    }
}

/** What the keychain answered: its status and, on success, the password, which the caller clears. */
internal class KeychainAnswer(val status: Int, val password: ByteArray? = null)

/** The generic-password calls the store makes. Each answers the keychain's `OSStatus`. */
internal interface KeychainCalls {
    fun find(service: String, account: String): KeychainAnswer

    /** Adds the item, or answers `errSecDuplicateItem` when there is one. */
    fun add(service: String, account: String, password: ByteArray): Int

    /** Replaces the password of the item there is, or answers `errSecItemNotFound`. */
    fun replace(service: String, account: String, password: ByteArray): Int
}

/**
 * The keychain through Security.framework and Java Native Access, in [keychain], or in the default search list when it
 * is null. Calls take turns, and each turns user interaction off for this process while it runs and back to what it
 * was after, so none of them can show a prompt.
 *
 * With interaction off, a locked keychain answers `errSecUserCanceled` to a lookup and `errSecAuthFailed` to an add,
 * as an access list that refuses this build may. After either, the keychain's lock state decides: a locked one answers
 * `errSecInteractionNotAllowed`.
 */
internal class SecurityKeychain(private val keychain: Pointer? = null) : KeychainCalls {
    override fun find(service: String, account: String): KeychainAnswer = quietly {
        val length = IntByReference()
        val data = PointerByReference()
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        val status = security.SecKeychainFindGenericPassword(keychain, serviceName.size, serviceName, accountName.size, accountName, length, data, null)
        if (status != 0) return@quietly KeychainAnswer(lockedOr(status))
        val content = data.value ?: return@quietly KeychainAnswer(status)
        try {
            KeychainAnswer(status, content.getByteArray(0, length.value))
        } finally {
            content.setMemory(0, length.value.toLong(), 0)
            security.SecKeychainItemFreeContent(null, content)
        }
    }

    override fun add(service: String, account: String, password: ByteArray): Int = quietly {
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        lockedOr(withMemory(password) { data -> security.SecKeychainAddGenericPassword(keychain, serviceName.size, serviceName, accountName.size, accountName, password.size, data, null) })
    }

    override fun replace(service: String, account: String, password: ByteArray): Int = quietly {
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        val item = PointerByReference()
        val found = security.SecKeychainFindGenericPassword(keychain, serviceName.size, serviceName, accountName.size, accountName, null, null, item)
        if (found != 0) return@quietly lockedOr(found)
        val reference = item.value ?: return@quietly ITEM_NOT_FOUND
        try {
            lockedOr(withMemory(password) { data -> security.SecKeychainItemModifyAttributesAndData(reference, null, password.size, data) })
        } finally {
            coreFoundation.CFRelease(reference)
        }
    }

    /** [status], or `errSecInteractionNotAllowed` when it may mean a locked keychain and the keychain is locked. */
    private fun lockedOr(status: Int): Int = if (status in LOCKED_OR_REFUSED && isLocked()) INTERACTION_NOT_ALLOWED else status

    /** Whether [keychain], or the default keychain when it is null, is locked. False when that can't be told. */
    private fun isLocked(): Boolean {
        val default = if (keychain == null) PointerByReference().takeIf { security.SecKeychainCopyDefault(it) == 0 }?.value ?: return false else null
        try {
            val state = IntByReference()
            return security.SecKeychainGetStatus(keychain ?: default, state) == 0 && state.value and UNLOCKED == 0
        } finally {
            default?.let(coreFoundation::CFRelease)
        }
    }

    private fun withMemory(bytes: ByteArray, use: (Memory) -> Int): Int {
        val memory = Memory(bytes.size.toLong()).apply { write(0, bytes, 0, bytes.size) }
        try {
            return use(memory)
        } finally {
            memory.clear()
            memory.close()
        }
    }

    private inline fun <T> quietly(call: () -> T): T = synchronized(LOCK) {
        val allowed = ByteArray(1)
        val known = security.SecKeychainGetUserInteractionAllowed(allowed) == 0
        val off = security.SecKeychainSetUserInteractionAllowed(0)
        // Without interaction turned off, a call could ask the person, so none is made.
        if (off != 0) throw UnsatisfiedLinkError("Keychain interaction could not be turned off.")
        try {
            call()
        } finally {
            if (known) security.SecKeychainSetUserInteractionAllowed(allowed[0])
        }
    }

    @Suppress("FunctionName")
    private interface Security : Library {
        fun SecKeychainFindGenericPassword(
            keychainOrArray: Pointer?, serviceNameLength: Int, serviceName: ByteArray, accountNameLength: Int, accountName: ByteArray,
            passwordLength: IntByReference?, passwordData: PointerByReference?, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainAddGenericPassword(
            keychain: Pointer?, serviceNameLength: Int, serviceName: ByteArray, accountNameLength: Int, accountName: ByteArray,
            passwordLength: Int, passwordData: Pointer, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainItemModifyAttributesAndData(itemRef: Pointer, attrList: Pointer?, length: Int, data: Pointer): Int
        fun SecKeychainItemFreeContent(attrList: Pointer?, data: Pointer?): Int
        fun SecKeychainCopyDefault(keychain: PointerByReference): Int
        fun SecKeychainGetStatus(keychain: Pointer?, status: IntByReference): Int
        fun SecKeychainGetUserInteractionAllowed(state: ByteArray): Int
        fun SecKeychainSetUserInteractionAllowed(state: Byte): Int
    }

    @Suppress("FunctionName")
    private interface CoreFoundation : Library {
        fun CFRelease(reference: Pointer)
    }

    private companion object {
        const val ITEM_NOT_FOUND = -25300
        const val INTERACTION_NOT_ALLOWED = -25308

        /** `errSecUserCanceled` and `errSecAuthFailed`. */
        val LOCKED_OR_REFUSED = setOf(-128, -25293)

        /** `kSecUnlockStateStatus`. */
        const val UNLOCKED = 1
        val LOCK = Any()
        val security: Security by lazy { Native.load("Security", Security::class.java) }
        val coreFoundation: CoreFoundation by lazy { Native.load("CoreFoundation", CoreFoundation::class.java) }
    }
}
