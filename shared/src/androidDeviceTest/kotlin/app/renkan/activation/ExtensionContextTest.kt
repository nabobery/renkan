package app.renkan.activation

import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.test.Test
import kotlin.test.assertEquals

class ExtensionContextTest {

    private val context = ExtensionContext(InstrumentationRegistry.getInstrumentation().targetContext)
    private val settings = context.getSharedPreferences("source_1", 0)

    @Test
    fun anEditorAppliesEachOfItsChangesOnce() {
        for (finish in listOf<SharedPreferences.Editor.() -> Unit>({ commit() }, { apply() })) {
            val kept = settings.edit()
            kept.clear().putString("a", "first").finish()
            settings.edit().putString("a", "newer").commit()
            kept.putString("b", "second").finish()
            assertEquals(mapOf<String, Any?>("a" to "newer", "b" to "second"), settings.all)
        }
    }

    @Test
    fun listenersHearOnlyOfTheKeysChangedSinceTheLastTime() {
        val changed = mutableListOf<String?>()
        settings.registerOnSharedPreferenceChangeListener { _, key -> changed += key }
        val kept = settings.edit()
        kept.putString("a", "1").apply()
        kept.remove("b").apply()
        kept.apply()
        assertEquals(listOf<String?>("a", "b"), changed)
    }
}
