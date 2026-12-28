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
        } catch (_: KeychainUnusable) {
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
            calls.add(SERVICE, account, key).let { added -> if (added == DUPLICATE_ITEM) replaceMalformed(key) else added }
        } catch (_: LinkageError) {
            throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
        } catch (_: KeychainUnusable) {
            throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
        }
        if (status != SUCCESS) throw SourceSecretsUnavailableException(if (status == ITEM_NOT_FOUND) KeyStoreProblem.Unavailable else problemOf(status))
    }

    /**
     * Replaces the item an add found with [key] only when it holds no key of the right length. A lookup may have
     * skipped a keychain it could not search and answered that there is none, so an item that holds a key, or can't be
     * read, is never replaced: every secret encrypted with it would be lost.
     */
    private fun replaceMalformed(key: ByteArray): Int {
        val found = calls.find(SERVICE, account)
        try {
            if (found.status != SUCCESS) return if (found.status == ITEM_NOT_FOUND) UNEXPLAINED else found.status
            if (found.password?.size == WrappingKeyLookup.KEY_BYTES) return UNEXPLAINED
        } finally {
            found.password?.fill(0)
        }
        return calls.replace(SERVICE, account, key)
    }

    /** Why a status other than success or a missing item kept the keychain from answering. */
    private fun problemOf(status: Int): KeyStoreProblem = when (status) {
        in LOCKED -> KeyStoreProblem.Locked
        in LOCKED_OR_REFUSED -> when (lockState()) {
            true -> KeyStoreProblem.Locked
            false -> KeyStoreProblem.Denied
            null -> KeyStoreProblem.Unavailable
        }
        in DENIED -> KeyStoreProblem.Denied
        else -> KeyStoreProblem.Unavailable
    }

    private fun lockState(): Boolean? = try {
        calls.isLocked()
    } catch (_: LinkageError) {
        null
    } catch (_: KeychainUnusable) {
        null
    }

    internal companion object {
        const val SERVICE = "app.renkan.source-secrets"

        private const val SUCCESS = 0
        private const val ITEM_NOT_FOUND = -25300
        private const val DUPLICATE_ITEM = -25299

        /** A status no keychain call answers, for an answer that can't be explained, which reads as unavailable. */
        private const val UNEXPLAINED = Int.MIN_VALUE

        /** Statuses that say the keychain is locked, or could only be read by asking the person. */
        private val LOCKED = setOf(
            -25308, // errSecInteractionNotAllowed
            -25315, // errSecInteractionRequired
            -25316, // errSecDataNotAvailable
            -67869, // errSecDatabaseLocked
        )

        /**
         * `errSecUserCanceled` and `errSecAuthFailed`. With interaction off, a locked keychain answers these to a lookup
         * and to an add, as an access list that refuses this build may, so the keychain's lock state decides.
         */
        private val LOCKED_OR_REFUSED = setOf(-128, -25293)

        /** Statuses that say the person, an access list or the system refused this app. */
        private val DENIED = setOf(
            -25243, // errSecNoAccessForItem
            -60005, // errAuthorizationDenied
            -60006, // errAuthorizationCanceled
            -34018, // errSecMissingEntitlement
            -61, // errSecWrPerm
        )
    }
}

/** What the keychain answered: its status and, on success, the password, which the caller clears. */
internal class KeychainAnswer(val status: Int, val password: ByteArray? = null)

/** The generic-password calls the store makes, all in one keychain. Each answers the keychain's `OSStatus`. */
internal interface KeychainCalls {
    fun find(service: String, account: String): KeychainAnswer

    /** Adds the item, or answers `errSecDuplicateItem` when there is one. */
    fun add(service: String, account: String, password: ByteArray): Int

    /** Replaces the password of the item there is, or answers `errSecItemNotFound`. */
    fun replace(service: String, account: String, password: ByteArray): Int

    /** Whether the keychain these calls use is locked, or null when that can't be told. */
    fun isLocked(): Boolean?
}

/** The keychain could not be used without the chance of a prompt, so the call was not made or its answer is not used. */
internal class KeychainUnusable : Exception()

/**
 * Runs [call] with keychain interaction off and puts back the setting [read] gave. A setting that can't be read is never
 * changed, a call is not made while interaction could not be turned off, and one whose setting could not be put back
 * fails with [KeychainUnusable], even when it ran.
 */
internal fun <T> withInteractionOff(read: () -> Byte?, write: (Byte) -> Boolean, call: () -> T): T {
    val before = read() ?: throw KeychainUnusable()
    if (!write(0)) throw KeychainUnusable()
    val result = try {
        call()
    } catch (failure: Throwable) {
        write(before)
        throw failure
    }
    if (!write(before)) throw KeychainUnusable()
    return result
}

/**
 * The keychain through Security.framework and Java Native Access: [keychain], or the default keychain when it is null.
 * Each call resolves that keychain once and looks up, stores and checks the lock state in it alone, never in the whole
 * search list. Calls take turns, each with interaction turned off for this process and the setting put back after, so
 * none of them can show a prompt.
 */
internal class SecurityKeychain(private val keychain: Pointer? = null) : KeychainCalls {
    override fun find(service: String, account: String): KeychainAnswer = quietly { target ->
        val length = IntByReference()
        val data = PointerByReference()
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        val status = security.SecKeychainFindGenericPassword(target, serviceName.size, serviceName, accountName.size, accountName, length, data, null)
        val content = data.value
        if (status != 0 || content == null) return@quietly KeychainAnswer(status)
        try {
            KeychainAnswer(status, content.getByteArray(0, length.value))
        } finally {
            content.setMemory(0, length.value.toLong(), 0)
            security.SecKeychainItemFreeContent(null, content)
        }
    }

    override fun add(service: String, account: String, password: ByteArray): Int = quietly { target ->
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        withMemory(password) { data -> security.SecKeychainAddGenericPassword(target, serviceName.size, serviceName, accountName.size, accountName, password.size, data, null) }
    }

    override fun replace(service: String, account: String, password: ByteArray): Int = quietly { target ->
        val (serviceName, accountName) = service.encodeToByteArray() to account.encodeToByteArray()
        val item = PointerByReference()
        val found = security.SecKeychainFindGenericPassword(target, serviceName.size, serviceName, accountName.size, accountName, null, null, item)
        if (found != 0) return@quietly found
        val reference = item.value ?: return@quietly ITEM_NOT_FOUND
        try {
            withMemory(password) { data -> security.SecKeychainItemModifyAttributesAndData(reference, null, password.size, data) }
        } finally {
            coreFoundation.CFRelease(reference)
        }
    }

    override fun isLocked(): Boolean? = quietly { target ->
        val state = IntByReference()
        if (security.SecKeychainGetStatus(target, state) != 0) null else state.value and UNLOCKED == 0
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

    /** Runs [call] on the keychain it uses, with interaction off. */
    private fun <T> quietly(call: (Pointer) -> T): T = synchronized(LOCK) {
        withInteractionOff(
            read = { ByteArray(1).takeIf { security.SecKeychainGetUserInteractionAllowed(it) == 0 }?.get(0) },
            write = { security.SecKeychainSetUserInteractionAllowed(it) == 0 },
        ) {
            if (keychain != null) return@withInteractionOff call(keychain)
            val default = PointerByReference()
            val status = security.SecKeychainCopyDefault(default)
            val target = default.value
            if (status != 0 || target == null) throw KeychainUnusable()
            try {
                call(target)
            } finally {
                coreFoundation.CFRelease(target)
            }
        }
    }

    @Suppress("FunctionName")
    private interface Security : Library {
        fun SecKeychainFindGenericPassword(
            keychainOrArray: Pointer, serviceNameLength: Int, serviceName: ByteArray, accountNameLength: Int, accountName: ByteArray,
            passwordLength: IntByReference?, passwordData: PointerByReference?, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainAddGenericPassword(
            keychain: Pointer, serviceNameLength: Int, serviceName: ByteArray, accountNameLength: Int, accountName: ByteArray,
            passwordLength: Int, passwordData: Pointer, itemRef: PointerByReference?,
        ): Int

        fun SecKeychainItemModifyAttributesAndData(itemRef: Pointer, attrList: Pointer?, length: Int, data: Pointer): Int
        fun SecKeychainItemFreeContent(attrList: Pointer?, data: Pointer?): Int
        fun SecKeychainCopyDefault(keychain: PointerByReference): Int
        fun SecKeychainGetStatus(keychain: Pointer, status: IntByReference): Int
        fun SecKeychainGetUserInteractionAllowed(state: ByteArray): Int
        fun SecKeychainSetUserInteractionAllowed(state: Byte): Int
    }

    @Suppress("FunctionName")
    private interface CoreFoundation : Library {
        fun CFRelease(reference: Pointer)
    }

    private companion object {
        const val ITEM_NOT_FOUND = -25300

        /** `kSecUnlockStateStatus`. */
        const val UNLOCKED = 1
        val LOCK = Any()
        val security: Security by lazy { Native.load("Security", Security::class.java) }
        val coreFoundation: CoreFoundation by lazy { Native.load("CoreFoundation", CoreFoundation::class.java) }
    }
}
