package app.renkan.activation

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.zip.ZipInputStream

/** The most a package's assets may hold together. */
internal class AssetLimits(val maxFiles: Int = 256, val maxBytes: Int = 8 * 1024 * 1024)

/**
 * The files below `assets/` in one package, by their whole name. Code among them is left out:
 * extensions carry some to start beside their own, which cannot work in their process.
 */
internal class PackageAssets private constructor(private val files: Map<String, ByteArray>) {
    val names: Set<String> get() = files.keys

    fun bytes(name: String): ByteArray? = files[name]

    companion object {
        private val CODE = Regex(""".*\.(?:apk|aar|jar|dex|so(?:\.\d+)*)""", RegexOption.IGNORE_CASE)

        /**
         * Reads the assets of [archive] and leaves it open.
         *
         * @throws IOException when they exceed [limits], or two have one name, of which others might read either.
         */
        fun read(archive: InputStream, limits: AssetLimits = AssetLimits()): PackageAssets {
            val files = LinkedHashMap<String, ByteArray>()
            var room = limits.maxBytes
            ZipInputStream(LeftOpen(archive)).use { zip ->
                while (true) {
                    val name = (zip.nextEntry ?: break).name
                    if (!isAsset(name)) continue
                    if (files.size == limits.maxFiles) throw IOException("The package has too many assets.")
                    val bytes = zip.readAtMost(room)
                    room -= bytes.size
                    if (files.put(name, bytes) != null) throw IOException("The package has two files named $name.")
                }
            }
            return PackageAssets(files)
        }

        private fun isAsset(name: String): Boolean {
            val parts = name.split('/')
            return parts.size > 1 && parts.first() == "assets" && parts.none { it.isEmpty() || it == "." || it == ".." } &&
                name.none { it == '\\' || it.isISOControl() } && !CODE.matches(name)
        }
    }
}

private class LeftOpen(archive: InputStream) : FilterInputStream(archive) {
    override fun close() = Unit
}

/** Reads the current entry, which may say nothing true of its size. */
internal fun ZipInputStream.readAtMost(limit: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(64 * 1024)
    while (true) {
        val count = read(chunk)
        if (count == -1) return bytes.toByteArray()
        if (bytes.size() + count > limit) throw IOException("The package is larger than Renkan accepts.")
        bytes.write(chunk, 0, count)
    }
}

/** Stands between one package's code and the [library] all share, so that its code finds its own [assets] as resources. */
internal class PackageResources(library: ClassLoader, private val assets: PackageAssets) : ClassLoader(library) {

    override fun findResource(name: String): URL? {
        val bytes = assets.bytes(name) ?: return null
        // The address is only shown. What it leads to is here, since a name may hold what separates parts of one.
        return URL("package", "", -1, "/$name", object : URLStreamHandler() {
            override fun openConnection(url: URL) = object : URLConnection(url) {
                override fun connect() = Unit
                override fun getInputStream() = ByteArrayInputStream(bytes)
            }
        })
    }
}
