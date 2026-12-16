package app.renkan.activation

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import app.renkan.catalog.CatalogLimits
import app.renkan.source.FetchPort
import dalvik.system.InMemoryDexClassLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.Injekt

/** Loads packages from open files. Only [TrialService] may call this, since what it loads is untrusted. */
internal object ExtensionCode {
    private const val MAX_CODE_BYTES = 64 * 1024 * 1024

    /** Android's own loader, so the library decides what else of this app is seen. */
    fun library(): ClassLoader = ExtensionLibrary(javaClass.classLoader!!, Context::class.java.classLoader)

    /** Gives every extension of this process what extensions ask their app for. Call it before any starts. */
    fun provide(application: Application, port: FetchPort) {
        Injekt.provide(Application::class.java, application)
        Injekt.provide(NetworkHelper::class.java, NetworkHelper(port))
        Injekt.provide(
            Json::class.java,
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            },
        )
    }

    /** Starts the entry classes of [code] and lets them create their sources. */
    fun start(code: OpenedCode, library: ClassLoader): List<Source> {
        val loader = loaderOf(codeOf(code.file), library)
        val sources = code.entryClasses.flatMap { name ->
            val constructor = Class.forName(name, true, loader).getDeclaredConstructor()
            constructor.isAccessible = true
            when (val entry = constructor.newInstance()) {
                is SourceFactory -> entry.createSources()
                is Source -> listOf(entry)
                else -> throw IllegalArgumentException("$name is neither a source nor a factory of sources.")
            }
        }
        if (sources.size > CatalogLimits().maxSourcesPerPackage) throw IllegalArgumentException("The package has ${sources.size} sources.")
        return sources
    }

    private fun codeOf(file: ParcelFileDescriptor): List<ByteBuffer> {
        val code = TreeMap<Int, ByteBuffer>()
        var room = MAX_CODE_BYTES
        ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(file)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val number = PackageArchive.CODE_FILE.matchEntire(entry.name)?.groupValues?.get(1)?.let { it.ifEmpty { "1" }.toInt() } ?: continue
                val bytes = zip.readAtMost(room)
                room -= bytes.size
                if (code.put(number, ByteBuffer.wrap(bytes)) != null) throw IOException("The package has two files named ${entry.name}.")
            }
        }
        if (code.isEmpty()) throw IOException("The package has no code.")
        return code.values.toList()
    }

    private fun ZipInputStream.readAtMost(limit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val count = read(chunk)
            if (count == -1) return bytes.toByteArray()
            if (bytes.size() + count > limit) throw IOException("The package has too much code.")
            bytes.write(chunk, 0, count)
        }
    }

    private fun loaderOf(code: List<ByteBuffer>, library: ClassLoader): ClassLoader = when {
        code.size == 1 -> InMemoryDexClassLoader(code.single(), library)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 -> InMemoryDexClassLoader(code.toTypedArray(), library)
        else -> throw ClassNotFoundException("support for several code files, which needs Android 8.1")
    }
}
