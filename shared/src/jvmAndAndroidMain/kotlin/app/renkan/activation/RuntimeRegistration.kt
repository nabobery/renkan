package app.renkan.activation

import java.util.Collections
import java.util.Properties

/**
 * What a Runtime that started in this process registered for extensions, and what they asked of it.
 *
 * An extension reads a module's version, then the module, then the lowest version the Runtime still
 * serves, each from a map by the module's name, on one thread. It reads the Runtime's version name
 * only to say why it refuses a module. Without having read the lowest version, that is the module it
 * is looking up. Otherwise it can be any module it got, because a missing function shows only later.
 */
internal class RuntimeRegistration private constructor(registered: Map<*, *>) {

    private val apis = registered[APIS] as? Map<*, *> ?: emptyMap<Any, Any>()
    private val lowestApis = registered[LOWEST_APIS] as? Map<*, *> ?: emptyMap<Any, Any>()
    private val entries = registered[ENTRIES] as? Map<*, *> ?: emptyMap<Any, Any>()
    private val answers = LinkedHashMap<String, ModuleAnswer>()

    /** The modules some request got, also when another one refused them. */
    private val got = HashSet<String>()

    /** The module this thread read the version of, until it reads the lowest one. */
    private val lookingUp = ThreadLocal<String?>()

    val modules: List<RuntimeModule> = apis.entries.mapNotNull { (name, api) ->
        if (name !is String || name.length !in 1..MAX_NAME || name.any { it.isISOControl() } || api !is Int || api < 1 || entries[name] == null) return@mapNotNull null
        RuntimeModule(name, api, lowestApis[name] as? Int ?: 1)
    }.take(MAX_MODULES)

    /** The modules extensions asked for until now, in that order. */
    val lookups: List<ModuleLookup>
        get() = synchronized(answers) { answers.map { (name, answer) -> ModuleLookup(name, answer) } }

    private val observed: Map<Any?, Any?> = Observed(
        registered + mapOf(
            APIS to Observed(apis) { name -> lookingUp.set(name as? String) },
            LOWEST_APIS to Observed(lowestApis) { name ->
                lookingUp.remove()
                note(name) {
                    answers.putIfAbsent(it, ModuleAnswer.Accepted)
                    got += it
                }
            },
        ),
    ) { key -> if (key == VERSION_NAME) refused() }

    private fun refused() {
        val name = lookingUp.get()
        lookingUp.remove()
        if (name != null) return note(name) { answers[it] = ModuleAnswer.TooOld }
        synchronized(answers) {
            got.filter { answers[it] == ModuleAnswer.Accepted }.forEach { answers[it] = if (got.size == 1) ModuleAnswer.Unsuitable else ModuleAnswer.Unclear }
        }
    }

    private fun note(name: Any?, change: (String) -> Unit) = synchronized(answers) {
        if (name is String && name.length in 1..MAX_NAME && name.none { it.isISOControl() } && (name in answers || answers.size < MAX_MODULES)) change(name)
    }

    /** Reports each key that is looked up, and behaves like [map] otherwise. */
    private class Observed(private val map: Map<*, *>, private val onGet: (Any?) -> Unit) : AbstractMap<Any?, Any?>() {
        override val entries: Set<Map.Entry<Any?, Any?>> get() = map.entries

        override fun get(key: Any?): Any? {
            onGet(key)
            return map[key]
        }
    }

    companion object {
        const val MAX_MODULES = 100
        private const val VERSION_NAME = "versionName"
        private const val APIS = "apis"
        private const val LOWEST_APIS = "minApis"
        private const val ENTRIES = "entries"
        private const val MAX_NAME = TrialAnswer.MAX_NAME

        /** Takes over what is registered in [properties], so later lookups are seen, or returns null when nothing is. */
        fun observe(properties: Properties = System.getProperties()): RuntimeRegistration? {
            val registered = properties[RuntimePackage.REGISTRATION] as? Map<*, *> ?: return null
            return RuntimeRegistration(Collections.unmodifiableMap(registered)).also { properties[RuntimePackage.REGISTRATION] = it.observed }
        }
    }
}
