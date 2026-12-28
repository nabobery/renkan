package app.renkan.source

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Keeps the wrapping key as a generic password in the person's login keychain, under [SERVICE] and [account], which
 * names this install. Every call runs with keychain prompts turned off, so a locked keychain, or an item whose access
 * list does not name this build, answers [WrappingKeyLookup.Unavailable] instead of asking the person.
 *
 * An item it finds is never changed: one that holds no key of [WrappingKeyLookup.KEY_BYTES] bytes is unavailable until
 * the person removes it, since it may belong to an install whose secrets it encrypts.
 */
internal class MacKeychainKeyStore(internal val account: String, private val calls: KeychainCalls = SecurityKeychain()) : WrappingKeyStore {
    override fun load(): WrappingKeyLookup = try {
        inKeychain { keychain ->
            val answer = keychain.find(SERVICE, account)
            val password = answer.password
            try {
                when {
                    answer.status == ITEM_NOT_FOUND -> WrappingKeyLookup.Missing
                    answer.status != SUCCESS -> WrappingKeyLookup.Unavailable(problemOf(answer.status, keychain))
                    password == null || password.size != WrappingKeyLookup.KEY_BYTES -> WrappingKeyLookup.Unavailable(KeyStoreProblem.Unavailable)
                    else -> WrappingKeyLookup.Present(password)
                }
            } finally {
                password?.fill(0)
            }
        }
    } catch (failure: SourceSecretsUnavailableException) {
        WrappingKeyLookup.Unavailable(failure.problem)
    }

    override fun save(key: ByteArray) {
        val problem = inKeychain { keychain ->
            when (val status = keychain.add(SERVICE, account, key)) {
                SUCCESS -> null
                // One the lookup found no key in, or that another Renkan kept since, is never changed.
                DUPLICATE_ITEM -> KeyStoreProblem.Unavailable
                else -> problemOf(status, keychain)
            }
        }
        problem?.let { throw SourceSecretsUnavailableException(it) }
    }

    /** Runs [use] in the keychain, or fails with [SourceSecretsUnavailableException] when it can't be reached quietly. */
    private fun <T> inKeychain(use: (KeychainSession) -> T): T = try {
        calls.session(use)
    } catch (_: LinkageError) {
        throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
    } catch (_: KeychainUnusable) {
        throw SourceSecretsUnavailableException(KeyStoreProblem.Unavailable)
    }

    /** Why a status other than success or a missing item kept [keychain] from answering. */
    private fun problemOf(status: Int, keychain: KeychainSession): KeyStoreProblem = when (status) {
        in LOCKED -> KeyStoreProblem.Locked
        in LOCKED_OR_REFUSED -> when (keychain.isLocked()) {
            true -> KeyStoreProblem.Locked
            false -> KeyStoreProblem.Denied
            null -> KeyStoreProblem.Unavailable
        }
        in DENIED -> KeyStoreProblem.Denied
        else -> KeyStoreProblem.Unavailable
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

/** Opens the keychain the store uses for one logical operation. */
internal interface KeychainCalls {
    /**
     * Runs [use] against one keychain, opened for this call alone and with keychain interaction off.
     *
     * @throws KeychainUnusable when that keychain can't be opened or reached without the chance of a prompt.
     */
    fun <T> session(use: (KeychainSession) -> T): T
}

/** The generic-password calls the store makes in the one keychain a [KeychainCalls.session] opened. Each answers its `OSStatus`. */
internal interface KeychainSession {
    fun find(service: String, account: String): KeychainAnswer

    /** Adds the item, or answers `errSecDuplicateItem` when there is one. */
    fun add(service: String, account: String, password: ByteArray): Int

    /** Whether the keychain is locked, or null when that can't be told. */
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
 * The Security.framework calls [SecurityKeychain] makes, each answering its `OSStatus` or null for a call that failed.
 * A keychain is an opaque reference the caller gives back to [release].
 */
internal interface SecurityCalls {
    fun interactionAllowed(): Byte?
    fun setInteractionAllowed(allowed: Byte): Boolean

    /** The keychain at [path], which Security.framework gives also for a file that isn't there. */
    fun open(path: String): Any?

    /** Where [keychain] is kept. */
    fun path(keychain: Any): String?

    /** The keychain's `SecKeychainStatus`, which only a keychain that exists answers. */
    fun status(keychain: Any): Int?

    fun find(keychain: Any, service: ByteArray, account: ByteArray): KeychainAnswer
    fun add(keychain: Any, service: ByteArray, account: ByteArray, password: ByteArray): Int
    fun release(keychain: Any)
}

/**
 * The keychain at the path [locate] gives, the login keychain, through [security]. Each session opens it once by that
 * path and looks up, stores and checks the lock state in it alone; the default keychain and the search list are never
 * consulted, so changing the default can't split an install across two keys. A path there is none for, or a keychain
 * that doesn't answer as the one at that path, is unusable. Sessions take turns, each with interaction turned off for
 * this process and the setting put back after, so none of them can show a prompt.
 */
internal class SecurityKeychain(private val locate: () -> String? = { loginKeychainPath() }, private val security: SecurityCalls = NativeSecurity) : KeychainCalls {
    override fun <T> session(use: (KeychainSession) -> T): T = synchronized(LOCK) {
        withInteractionOff(security::interactionAllowed, security::setInteractionAllowed) {
            val path = locate() ?: throw KeychainUnusable()
            val keychain = security.open(path) ?: throw KeychainUnusable()
            try {
                if (security.status(keychain) == null || !isAt(keychain, path)) throw KeychainUnusable()
                use(Session(keychain))
            } finally {
                security.release(keychain)
            }
        }
    }

    private fun isAt(keychain: Any, path: String): Boolean = try {
        security.path(keychain)?.let { Path.of(it).toRealPath().toString() } == path
    } catch (_: IOException) {
        false
    } catch (_: InvalidPathException) {
        false
    }

    private inner class Session(private val keychain: Any) : KeychainSession {
        override fun find(service: String, account: String) = security.find(keychain, service.encodeToByteArray(), account.encodeToByteArray())

        override fun add(service: String, account: String, password: ByteArray) =
            security.add(keychain, service.encodeToByteArray(), account.encodeToByteArray(), password)

        override fun isLocked(): Boolean? = security.status(keychain)?.let { it and UNLOCKED == 0 }
    }

    private companion object {
        /** `kSecUnlockStateStatus`. */
        const val UNLOCKED = 1
        val LOCK = Any()
    }
}

/** [SecurityCalls] through Security.framework and Java Native Access. */
internal object NativeSecurity : SecurityCalls {
    override fun interactionAllowed(): Byte? = ByteArray(1).takeIf { security.SecKeychainGetUserInteractionAllowed(it) == 0 }?.get(0)

    override fun setInteractionAllowed(allowed: Byte) = security.SecKeychainSetUserInteractionAllowed(allowed) == 0

    override fun open(path: String): Any? {
        val keychain = PointerByReference()
        return if (security.SecKeychainOpen(path, keychain) == 0) keychain.value else null
    }

    override fun path(keychain: Any): String? {
        val buffer = ByteArray(PATH_BYTES)
        val length = IntByReference(buffer.size)
        if (security.SecKeychainGetPath(keychain as Pointer, length, buffer) != 0 || length.value !in 1..buffer.size) return null
        return buffer.decodeToString(0, length.value)
    }

    override fun status(keychain: Any): Int? {
        val state = IntByReference()
        return if (security.SecKeychainGetStatus(keychain as Pointer, state) == 0) state.value else null
    }

    override fun find(keychain: Any, service: ByteArray, account: ByteArray): KeychainAnswer {
        val length = IntByReference()
        val data = PointerByReference()
        val status = security.SecKeychainFindGenericPassword(keychain as Pointer, service.size, service, account.size, account, length, data, null)
        val content = data.value
        if (status != 0 || content == null) return KeychainAnswer(status)
        try {
            return KeychainAnswer(status, content.getByteArray(0, length.value))
        } finally {
            content.setMemory(0, length.value.toLong(), 0)
            security.SecKeychainItemFreeContent(null, content)
        }
    }

    override fun add(keychain: Any, service: ByteArray, account: ByteArray, password: ByteArray): Int = withMemory(password) { data ->
        security.SecKeychainAddGenericPassword(keychain as Pointer, service.size, service, account.size, account, password.size, data, null)
    }

    override fun release(keychain: Any) = coreFoundation.CFRelease(keychain as Pointer)

    private fun withMemory(bytes: ByteArray, use: (Memory) -> Int): Int {
        val memory = Memory(bytes.size.toLong()).apply { write(0, bytes, 0, bytes.size) }
        try {
            return use(memory)
        } finally {
            memory.clear()
            memory.close()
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

        fun SecKeychainItemFreeContent(attrList: Pointer?, data: Pointer?): Int
        fun SecKeychainOpen(pathName: String, keychain: PointerByReference): Int
        fun SecKeychainGetPath(keychain: Pointer, ioPathLength: IntByReference, pathName: ByteArray): Int
        fun SecKeychainGetStatus(keychain: Pointer, status: IntByReference): Int
        fun SecKeychainGetUserInteractionAllowed(state: ByteArray): Int
        fun SecKeychainSetUserInteractionAllowed(state: Byte): Int
    }

    @Suppress("FunctionName")
    private interface CoreFoundation : Library {
        fun CFRelease(reference: Pointer)
    }

    /** `PATH_MAX`, with room for the terminating zero. */
    private const val PATH_BYTES = 1025

    private val security: Security by lazy { Native.load("Security", Security::class.java) }
    private val coreFoundation: CoreFoundation by lazy { Native.load("CoreFoundation", CoreFoundation::class.java) }
}

/**
 * The real path of the login keychain in [home], or null when there is no such file. It is the only keychain the store
 * uses, whichever keychain is the default.
 */
internal fun loginKeychainPath(home: Path = Path.of(System.getProperty("user.home"))): String? = try {
    home.resolve("Library/Keychains/login.keychain-db").takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }?.toRealPath()?.toString()
} catch (_: IOException) {
    null
} catch (_: InvalidPathException) {
    null
}
