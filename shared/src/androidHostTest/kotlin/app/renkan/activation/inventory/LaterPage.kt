package app.renkan.activation.inventory

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.preference.PreferenceScreen
import dalvik.system.DexClassLoader
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.SourceFactory
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import uy.kohesive.injekt.Injekt

internal const val FIXTURE_INITIALIZED = "renkan.test.laterPageInitialized"

internal class Absent

internal class LaterPage {
    companion object {
        init {
            System.setProperty(FIXTURE_INITIALIZED, "true")
        }
    }

    fun fetch(factory: SourceFactory, source: CatalogueSource, page: Int): Any {
        if (page == 1) return factory.createSources()
        return source.id
    }

    fun parse(value: String) = Uri.parse(Jsoup.parse(value).title())
    fun platform(loader: DexClassLoader, json: JSONObject) = listOf(loader, json)
    fun descriptorOnly(values: Array<Absent>) = values.size
    fun libraries(request: Request, job: Job) = listOf(request.url, job.isActive, Json.Default, Injekt)
    fun settings(screen: PreferenceScreen, context: Context) {
        val preferences = context.getSharedPreferences(screen.toString(), 0)
        preferences.edit().putBoolean("show", preferences.getBoolean("show", true)).apply()
    }
    fun image(context: Context) = BitmapFactory.decodeStream(context.assets.open("image"))
    fun callback() = Runnable { println("done") }
    fun lookup() = "example.optional.Parser"
    fun registration() = "keiyoushi.runtime.v1"
}
