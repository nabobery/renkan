package uy.kohesive.injekt.api

import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.concurrent.ConcurrentHashMap

interface InjektFactory {
    fun <R : Any> getInstance(forType: Type): R
}

class InjektScope internal constructor() : InjektFactory {
    private val provided = ConcurrentHashMap<Type, Any>()

    internal fun <T : Any> provide(type: Class<T>, instance: T) {
        provided[type] = instance
    }

    @Suppress("UNCHECKED_CAST")
    override fun <R : Any> getInstance(forType: Type): R =
        provided[forType] as R? ?: throw NoClassDefFoundError("${(forType as? Class<*>)?.name ?: forType} from the app")
}

/** Names the type [T] of a subclass, which is how compiled extensions say what they ask for. */
abstract class FullTypeReference<T> protected constructor() {
    val type: Type = (javaClass.genericSuperclass as? ParameterizedType)?.actualTypeArguments?.single()
        ?: throw IllegalArgumentException("${javaClass.name} names no type.")
}
