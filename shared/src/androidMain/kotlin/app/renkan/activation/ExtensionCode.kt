package app.renkan.activation

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import app.renkan.source.FetchPort
import dalvik.system.InMemoryDexClassLoader
import eu.kanade.tachiyomi.source.Source
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.zip.ZipInputStream
import uy.kohesive.injekt.Injekt

/** Loads packages from open files. Only [TrialService] may call this, since what it loads is untrusted. */
internal object ExtensionCode {
    private const val MAX_CODE_BYTES = 64 * 1024 * 1024

    /** Android's own loader, so the library decides what else of this app is seen. */
    fun library(): ClassLoader = ExtensionLibrary(javaClass.classLoader!!, Context::class.java.classLoader)

    /** Gives every extension of this process what extensions ask their app for. Call it before any starts. */
    fun provide(application: Application, port: FetchPort) {
        Injekt.provide(Application::class.java, application)
        ExtensionEntries.provide(port)
    }

    /** Starts the entry classes of [code] and lets them create their sources. */
    fun start(code: OpenedCode, library: ClassLoader): List<Source> {
        val assets = FileInputStream(code.file.fileDescriptor).let { file -> PackageAssets.read(file).also { file.channel.position(0) } }
        return ExtensionEntries.start(code.entryClasses, loaderOf(codeOf(code.file), PackageResources(library, assets)))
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

    private fun loaderOf(code: List<ByteBuffer>, library: ClassLoader): ClassLoader = when {
        code.size == 1 -> InMemoryDexClassLoader(code.single(), library)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 -> InMemoryDexClassLoader(code.toTypedArray(), library)
        else -> throw ClassNotFoundException("support for several code files, which needs Android 8.1")
    }
}
