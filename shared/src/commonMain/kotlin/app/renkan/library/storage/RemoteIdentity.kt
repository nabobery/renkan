package app.renkan.library.storage

import app.renkan.activation.Sha256
import app.renkan.catalog.SourceId
import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/** Refuses blank text and text that would not come back whole, so that two identities never become one. */
internal fun requireIdentity(text: String, what: String) {
    require(text.isNotBlank()) { "$what cannot be blank." }
    requireWholeText(text, what)
}

/**
 * Refuses text that SQLite drivers read back as another: the driver on iOS cuts text at a NUL
 * character, and half of a surrogate pair is replaced.
 */
internal fun requireWholeText(text: String, what: String) {
    requireNoNul(text, what)
    require(text.hasWholeSurrogatePairs()) { "$what cannot contain half of a surrogate pair." }
}

private fun requireNoNul(text: String, what: String) = require('\u0000' !in text) { "$what cannot contain a NUL character." }

private fun String.hasWholeSurrogatePairs(): Boolean = indices.all { index ->
    when {
        this[index].isHighSurrogate() -> getOrNull(index + 1)?.isLowSurrogate() == true
        this[index].isLowSurrogate() -> getOrNull(index - 1)?.isHighSurrogate() == true
        else -> true
    }
}

/** App-owned identity of one configured source. Everything added from it belongs to this ID. */
@JvmInline
value class SourceInstanceId(val value: String)

/**
 * App-owned identity of one way of signing in to a server. It says that two configurations are
 * separate, never who signs in, so it must not hold an account name, a password or a token.
 */
@JvmInline
value class SourceProfileId(val value: String) {
    init {
        requireIdentity(value, "A profile ID")
    }

    companion object {
        /** The profile of a source that was set up once. */
        val Default = SourceProfileId("default")

        fun random() = SourceProfileId(Uuid.random().toString())
    }
}

/**
 * The server a person set for a source, as part of its identity. Equal servers have equal [address]:
 * the scheme and host are lowercase, and the default port, a final dot of the host and final
 * slashes are left out. Nothing else is normalized, so a server written in two other ways counts as
 * two servers rather than sharing a library by mistake. A path that servers could read in more than
 * one way is refused. Being a server here permits no connection.
 */
@JvmInline
value class SourceServer private constructor(val address: String) {

    override fun toString(): String = address

    companion object {
        private const val MAX_LENGTH = 2048
        private val invalidInPath = Regex("[^A-Za-z0-9._~!$&'()*+,;=:/%-]|%(?![0-9A-Fa-f]{2})")
        private val ambiguousInPath = Regex("%(?:25|2[EeFf]|5[Cc])|\\\\|(?:^|/)\\.{1,2}(?![A-Za-z0-9._~-])")
        private val encodedBytes = Regex("(?:%[0-9A-Fa-f]{2})+")
        private val defaultPorts = mapOf("http" to 80, "https" to 443)

        /**
         * Reads an HTTP or HTTPS address with an ASCII host and an optional port and path. Returns
         * null for any other text, and for a user name, password, query or fragment, which could
         * carry a credential.
         */
        fun parse(text: String): SourceServer? {
            if (text.length > MAX_LENGTH || text.any { it !in '!'..'~' || it in "?#@\\" }) return null
            val scheme = text.substringBefore("://", missingDelimiterValue = "").lowercase()
            val defaultPort = defaultPorts[scheme] ?: return null
            val rest = text.substringAfter("://")
            val authority = rest.substringBefore('/')
            val path = rest.removePrefix(authority).trimEnd('/')
            if (!isUnambiguousPath(path) || invalidInPath in path) return null

            val bracketed = authority.startsWith('[')
            val host = (if (bracketed) authority.substringBefore(']', "") + "]" else authority.substringBefore(':')).lowercase()
            val portText = authority.drop(host.length)
            val name = if (bracketed) host else host.removeSuffix(".")
            if (!(if (bracketed) isIpv6Literal(name) else isHostName(name))) return null
            val port = when {
                portText.isEmpty() -> defaultPort
                portText[0] != ':' || portText.length !in 2..6 || portText.drop(1).any { it !in '0'..'9' } -> return null
                else -> portText.drop(1).toInt().takeIf { it in 1..65_535 } ?: return null
            }
            return SourceServer("$scheme://$name${if (port == defaultPort) "" else ":$port"}$path")
        }

        /**
         * Whether every server and proxy finds the same segments in [path], still encoded. Some
         * decode separators and dots first, or drop what follows a semicolon, and then leave a
         * directory that others stay in. So dots at the start of a segment may only begin a plain name,
         * and what is encoded must be UTF-8 text without control characters, in its one valid form.
         */
        internal fun isUnambiguousPath(path: String): Boolean = ambiguousInPath !in path && decoded(path)?.none(Char::isISOControl) == true

        private fun decoded(path: String): String? = try {
            path.replace(encodedBytes) { run ->
                run.value.split('%').drop(1).map { it.toInt(16).toByte() }.toByteArray().decodeToString(throwOnInvalidSequence = true)
            }
        } catch (_: CharacterCodingException) {
            null
        }

        internal fun stored(address: String): SourceServer = SourceServer(address)

        /** Eight groups in brackets, where `::` once stands for one group or more and an IPv4 address for the last two. */
        private fun isIpv6Literal(host: String): Boolean {
            val halves = host.removePrefix("[").removeSuffix("]").split("::")
            if (halves.size > 2) return false
            val groups = halves.map { if (it.isEmpty()) emptyList() else it.split(':') }
            val count = groups.flatten().size
            val embedded = groups.last().lastOrNull()?.takeIf { '.' in it }
            if (embedded != null && !isIpv4Address(embedded)) return false
            val plain = if (embedded == null) groups.flatten() else groups.flatten().dropLast(1)
            if (!plain.all { group -> group.length in 1..4 && group.all { it in '0'..'9' || it in 'a'..'f' } }) return false
            val total = count + if (embedded == null) 0 else 1
            return if (halves.size == 2) total <= 7 else total == 8
        }

        private fun isIpv4Address(text: String): Boolean {
            val parts = text.split('.')
            return parts.size == 4 && parts.all { part ->
                part.length in 1..3 && part.all { it in '0'..'9' } && part.toInt() <= 255 && (part.length == 1 || part[0] != '0')
            }
        }

        private fun isHostName(host: String) =
            host.length <= 253 && host.split('.').all { label -> label.length in 1..63 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' } }
    }
}

/**
 * What a source instance is set up as. The same source with another [server] or [profile] is
 * another instance with its own library. [server] is null for a source that has only its own.
 */
data class SourceConfiguration(
    /** The extension package that provides the source. */
    val packageName: String,
    val sourceId: SourceId,
    val server: SourceServer? = null,
    val profile: SourceProfileId = SourceProfileId.Default,
) {
    init {
        requireIdentity(packageName, "A package name")
        require(sourceId.value != 0L) { "Source ID 0 is reserved and names no remote source." }
    }
}

/** Where the person approved a package from: one repository and one signer. */
data class SourceOrigin(val repositoryId: RepositoryId, val signer: Sha256)

/** The last known names to show for a source. They identify nothing. */
data class SourceLabels(
    val name: String? = null,
    val language: String = "",
    /** What the person calls the profile, or null when it needs no name. */
    val profileName: String? = null,
) {
    init {
        require(name == null || name.isNotBlank()) { "A source name cannot be blank." }
        require(profileName == null || profileName.isNotBlank()) { "A profile name cannot be blank." }
        for (label in listOfNotNull(name, language, profileName)) requireNoNul(label, "A source label")
    }
}

/**
 * A configured source as stored. It is never deleted, so what was added from it keeps its identity
 * after its repository or extension is gone.
 */
data class SourceInstance(
    val id: SourceInstanceId,
    val configuration: SourceConfiguration,
    /** The repository it is connected to, or null once that was removed. */
    val repositoryId: RepositoryId?,
    /** The address of the repository it was last connected to. */
    val repositoryAddress: String,
    val signer: Sha256,
    val labels: SourceLabels,
    val enabled: Boolean,
    /** Grows whenever the source is turned off or on, connected again or loses its repository, and when the extension or Runtime it can use changes, ends or returns. */
    val connection: Long,
) {
    /** With the language for a website, since an extension may offer one website in several, each as a source of its own. */
    val displayName: String get() {
        val name = labels.name ?: configuration.sourceId.toString()
        return if (configuration.server != null || labels.language.isBlank()) name else "$name (${labels.language})"
    }
}

/**
 * An edition as its source lists it. Keys are opaque text the source keeps stable, stored verbatim,
 * and refused when they contain a NUL character or half of a surrogate pair. An address that
 * expires or carries a token is not a key. Titles, names, numbers and translations are only shown,
 * so equal ones never join two entries.
 *
 * Writes copy [chapters] and check the copy again.
 *
 * @throws RepeatedChapterKeyException when two [chapters] have one key.
 */
data class RemoteEditionListing(
    val seriesKey: String,
    val seriesTitle: String,
    /** Every chapter in the order the source lists them. */
    val chapters: List<RemoteChapterListing>,
    /** Tells editions of one series apart, or null when the source has one edition of each. */
    val editionKey: String? = null,
    val editionName: String? = null,
) {
    init {
        requireIdentity(seriesKey, "A series key")
        if (editionKey != null) requireIdentity(editionKey, "An edition key")
        require(seriesTitle.isNotBlank()) { "A series title cannot be blank." }
        val keys = HashSet<String>()
        chapters.forEach { if (!keys.add(it.key)) throw RepeatedChapterKeyException(it.key) }
    }
}

/**
 * A source listed two chapters under [key], so the key names neither. Nothing of the listing is
 * stored, and the one stored before stays as it is.
 */
class RepeatedChapterKeyException(val key: String) : IllegalArgumentException("The source lists more than one chapter as $key.")

/**
 * [number] is verbatim and may repeat, as for two translations of one chapter. [translation] is
 * shown, and [groups] are who made it, one by one as the source names them.
 */
data class RemoteChapterListing(
    val key: String,
    val name: String? = null,
    val number: String? = null,
    val translation: String? = null,
    val groups: List<String> = listOfNotNull(translation),
) {
    init {
        requireIdentity(key, "A chapter key")
        require(groups.none { it.isBlank() }) { "A group name cannot be blank." }
        require(name == null || name.isNotBlank()) { "A chapter name cannot be blank." }
    }
}
