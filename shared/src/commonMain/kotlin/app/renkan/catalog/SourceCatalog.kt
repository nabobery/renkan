package app.renkan.catalog

import kotlin.jvm.JvmInline

/**
 * The 64-bit ID an extension repository gives one source.
 *
 * Wherever an ID leaves Kotlin as text, such as JSON or a JavaScript interface, write it with
 * [toString] and read it with [parse]. Many JSON readers convert numbers to 64-bit floating point,
 * which changes most catalog IDs because they exceed 2^53.
 */
@JvmInline
value class SourceId(val value: Long) {

    /** Signed decimal digits, the only form [parse] accepts. */
    override fun toString(): String = value.toString()

    companion object {
        /**
         * Reads the form [toString] writes: ASCII digits with an optional leading `-`, no `+`, no
         * whitespace, no leading zeros and no `-0`. Returns null for any other text or a value outside
         * the signed 64-bit range, so `007` is never read as `7`.
         */
        fun parse(text: String): SourceId? {
            val digits = text.removePrefix("-")
            if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
            if (digits[0] == '0' && text != "0") return null
            return text.toLongOrNull()?.let(::SourceId)
        }
    }
}

/**
 * An extension repository's index as published, in index order.
 *
 * [separateListUrl] is the address of a package list published apart from the index. Decoding never
 * fetches it, and [packages] holds only the packages embedded in the index.
 */
data class SourceCatalog(
    val repository: CatalogRepository,
    val packages: List<CatalogPackage>,
    val separateListUrl: String?,
) {
    /** Every source of every package, in index order. */
    val sources: List<CatalogSource> get() = packages.flatMap { it.sources }
}

/** What a repository says about itself. Shown when asking whether to trust it, never verified here. */
data class CatalogRepository(
    val name: String,
    val badgeLabel: String,
    /** The repository's statement of its package signing key, verbatim. */
    val signingKey: String,
    val website: String,
    val discord: String?,
    /** The repository's icon address, when the index lists one. */
    val iconUrl: String?,
)

/**
 * One extension package, which may provide several sources. Text fields are verbatim, and a field the
 * index omits holds its proto3 default: empty text, 0 or [ContentWarning.Unspecified].
 */
data class CatalogPackage(
    val name: String,
    val packageName: String,
    val apkUrl: String,
    val iconUrl: String,
    /** A signed JVM build of the same package for desktop hosts, or empty when the repository lists none. */
    val jarUrl: String,
    /** The extension library version the package declares, such as `1.6`. */
    val extensionLibrary: String,
    val versionCode: Long,
    val versionName: String,
    val contentWarning: ContentWarning,
    val sources: List<CatalogSource>,
) {
    fun offer(host: PackageHost): PackageOffer? = when (host) {
        PackageHost.Android -> PackageOffer(PackageFormat.Apk, apkUrl)
        PackageHost.Desktop -> PackageOffer(PackageFormat.Jar, jarUrl)
        PackageHost.Other -> null
    }?.takeIf { it.url.isNotBlank() }

    val support: PackageSupport get() = support(PackageHost.Android)

    fun support(host: PackageHost): PackageSupport {
        val missing = offer(host) == null
        val reasons = buildList {
            if (extensionLibrary !in SUPPORTED_LIBRARIES) add(UnsupportedReason.ExtensionLibrary(extensionLibrary))
            if (missing && host == PackageHost.Android) add(UnsupportedReason.NoAndroidPackage)
            if (contentWarning is ContentWarning.Unrecognized) add(UnsupportedReason.UnrecognizedContentWarning(contentWarning.code))
            if (sources.isEmpty()) add(UnsupportedReason.NoSources)
            sources.filter { it.id == UnsupportedReason.ReservedSourceId.ID }.forEach { add(UnsupportedReason.ReservedSourceId(it.id)) }
        }
        if (missing && host != PackageHost.Android) return PackageSupport.Unsupported(reasons, missingFor = host)
        return if (reasons.isEmpty()) PackageSupport.Supported else PackageSupport.Unsupported(reasons)
    }

    companion object {
        /** Library versions the reference Android loader accepts, compared as exact text. */
        val SUPPORTED_LIBRARIES: Set<String> = setOf("1.4", "1.6")
    }
}

/** One source a package provides. [message] is the repository's notice about it, when present. */
data class CatalogSource(
    val id: SourceId,
    val name: String,
    val language: String,
    val homeUrl: String,
    val mirrorUrls: List<String>,
    val message: String?,
)

/** The content warning a repository declares for a package. */
sealed interface ContentWarning {
    /** The number the index gives this warning, which [of] reads. */
    val code: Long

    data object Unspecified : ContentWarning {
        override val code = 0L
    }

    data object Safe : ContentWarning {
        override val code = 1L
    }

    data object Mixed : ContentWarning {
        override val code = 2L
    }

    data object Nsfw : ContentWarning {
        override val code = 3L
    }

    /** A value this version does not know. It is never treated as safe. */
    data class Unrecognized(override val code: Long) : ContentWarning

    companion object {
        fun of(code: Long): ContentWarning = when (code) {
            0L -> Unspecified
            1L -> Safe
            2L -> Mixed
            3L -> Nsfw
            else -> Unrecognized(code)
        }
    }
}

enum class PackageHost { Android, Desktop, Other }

enum class PackageFormat(val host: PackageHost) {
    Apk(PackageHost.Android),
    Jar(PackageHost.Desktop),
}

data class PackageOffer(val format: PackageFormat, val url: String)

sealed interface PackageSupport {
    data object Supported : PackageSupport

    /** The package stays listed so it can be shown with [reasons], in a fixed order. */
    data class Unsupported(val reasons: List<UnsupportedReason>, val missingFor: PackageHost? = null) : PackageSupport
}

sealed interface UnsupportedReason {
    /** The package declares an extension library version other than those supported. */
    data class ExtensionLibrary(val declared: String) : UnsupportedReason

    /** The repository lists no Android package to download. */
    data object NoAndroidPackage : UnsupportedReason

    data class UnrecognizedContentWarning(val code: Long) : UnsupportedReason

    data object NoSources : UnsupportedReason

    /**
     * A source uses an ID the reference Android readers reserve for their own local source, 0. An
     * index that omits a source's ID also yields 0, so such a source never names a usable remote source.
     */
    data class ReservedSourceId(val id: SourceId) : UnsupportedReason {
        companion object {
            val ID = SourceId(0)
        }
    }
}
