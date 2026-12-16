package app.renkan.activation

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * The application extensions are given in [TrialService]'s process. Their settings start as [given],
 * by file and key, and last as long as that process, because it has no files.
 */
internal class ExtensionContext(base: Context, given: Map<String, Map<String, String>> = emptyMap()) : Application() {

    private val settings = ConcurrentHashMap<String, SharedPreferences>(given.mapValues { MemorySettings(it.value) })

    init {
        attachBaseContext(ContextWrapper(base))
    }

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = settings.getOrPut(name.orEmpty()) { MemorySettings(emptyMap()) }
}

private class MemorySettings(given: Map<String, String>) : SharedPreferences {

    private val values = HashMap<String, Any>(given)
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    private inline fun <reified T> value(key: String?, default: T): T = synchronized(values) { values[key]?.let { it as T } ?: default }

    override fun getAll(): Map<String, *> = synchronized(values) { HashMap(values) }
    override fun getString(key: String?, defValue: String?): String? = value(key, defValue)
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? = value(key, defValues)
    override fun getInt(key: String?, defValue: Int): Int = value(key, defValue)
    override fun getLong(key: String?, defValue: Long): Long = value(key, defValue)
    override fun getFloat(key: String?, defValue: Float): Float = value(key, defValue)
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = value(key, defValue)
    override fun contains(key: String?): Boolean = synchronized(values) { key in values }
    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(values) { listeners += listener }
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(values) { listeners -= listener }
    }

    /** Collects changes by key until they are committed, where null removes the key. */
    private inner class Editor : SharedPreferences.Editor {
        private val changes = LinkedHashMap<String, Any?>()
        private var clear = false

        private fun change(key: String?, value: Any?) = apply { changes[key.orEmpty()] = value }

        override fun putString(key: String?, value: String?) = change(key, value)
        override fun putStringSet(key: String?, values: Set<String>?) = change(key, values?.toSet())
        override fun putInt(key: String?, value: Int) = change(key, value)
        override fun putLong(key: String?, value: Long) = change(key, value)
        override fun putFloat(key: String?, value: Float) = change(key, value)
        override fun putBoolean(key: String?, value: Boolean) = change(key, value)
        override fun remove(key: String?) = change(key, null)
        override fun clear() = apply { clear = true }

        override fun commit(): Boolean {
            val (changed, told) = synchronized(values) {
                if (clear) values.clear()
                for ((key, value) in changes) if (value == null) values -= key else values[key] = value
                val keys = changes.keys.toList()
                clear = false
                changes.clear()
                keys to listeners.toList()
            }
            for (key in changed) told.forEach { it.onSharedPreferenceChanged(this@MemorySettings, key) }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
