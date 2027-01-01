package app.renkan.activation

import app.renkan.catalog.CatalogLimits
import app.renkan.catalog.SourceId
import app.renkan.source.FetchPort
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import java.lang.reflect.InvocationTargetException
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.Injekt

/**
 * Starts a package's entry classes wherever its code runs, once a loader of that platform has its
 * classes. Only the isolated process on Android and the confined helper on the desktop call this.
 */
internal object ExtensionEntries {
    private const val MAX_CAUSES = 20

    /** How Android's loader quotes the class it did not find, before it lists where it looked. */
    private val NAMED_CLASS = Regex("""^Didn't find class "([^"]+)"""")

    /** Gives every extension of this process what it asks its app for besides the app itself. Call it before any starts. */
    fun provide(port: FetchPort) {
        Injekt.provide(NetworkHelper::class.java, NetworkHelper(port))
        Injekt.provide(
            Json::class.java,
            Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            },
        )
    }

    /** Starts the [entryClasses] that [loader] finds and lets them create their sources. */
    fun start(entryClasses: List<String>, loader: ClassLoader): List<Source> {
        val sources = entryClasses.flatMap { name ->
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

    /** What a trial says of [sources], as their code gives them. */
    fun provided(sources: List<Source>): List<ProvidedSource> = sources.map { ProvidedSource(SourceId(it.id), it.name, (it as? CatalogueSource)?.lang.orEmpty()) }

    /** How a trial that threw [failure] ended. */
    fun outcomeOf(failure: Throwable): TrialOutcome {
        val causes = generateSequence(failure) { it.cause ?: it.suppressed.firstOrNull() }.take(MAX_CAUSES).toList()
        // The innermost names what is missing, and those around it only the classes that needed it. Android 8 attaches it as suppressed.
        val missing = causes.lastOrNull { it is ClassNotFoundException || it is NoClassDefFoundError || it is IncompatibleClassChangeError }
        if (missing != null) return TrialOutcome.Incompatible(missing.message.orEmpty().let { NAMED_CLASS.find(it)?.groupValues?.get(1) ?: it })
        val reported = causes.firstOrNull { it !is InvocationTargetException && it !is ExceptionInInitializerError } ?: failure
        return TrialOutcome.Failed("${reported.javaClass.name}: ${reported.message}")
    }
}
