package app.renkan.activation.inventory

import app.renkan.activation.RuntimePackage
import java.nio.file.Files
import java.nio.file.Path

private val androidNamespaces = listOf(
    "android/", "dalvik/", "org/json/", "org/w3c/dom/", "org/xml/sax/", "org/xmlpull/v1/", "org/apache/http/",
)

internal fun extensionLibraries(value: String?): Map<String, String> = buildMap {
    checkNotNull(value) { "Run :shared:testAndroidHostTest to supply renkan.extensionLibraries" }
    for (entry in value.split(';')) {
        val key = entry.substringBefore('=')
        check(put(key, entry.substringAfter('=')) == null) { "Duplicate extension library filename '$key'" }
    }
}

internal class HostApi {
    private class Supplied(val provider: String, val type: ClassFile)
    private val classes = mutableMapOf<String, Supplied?>()
    private val renkan = listOf("eu/kanade/tachiyomi/", "uy/kohesive/injekt/", "androidx/preference/")
    private val libraries = extensionLibraries(System.getProperty("renkan.extensionLibraries"))

    private fun supplied(owner: String): Supplied? {
        if (owner in classes) return classes[owner]
        val api = read(owner)
        classes[owner] = api
        return api
    }

    private fun read(owner: String): Supplied? {
        val resource = javaClass.getResource("/$owner.class") ?: return null
        val provider = when {
            resource.protocol == "jrt" -> "JDK"
            renkan.any { owner.startsWith(it) } -> "Renkan"
            else -> {
                val file = resource.path.substringBefore("!/").substringAfterLast('/')
                libraries[file] ?: return null
            }
        }
        val bytes = resource.openStream().use { it.readNBytes(CLASS_LIMIT + 1) }
        accept(bytes.size <= CLASS_LIMIT, "Host class size")
        val type = readClass(bytes, supplied = true)
        accept(type.name == owner, "Host class name")
        return Supplied(provider, type)
    }

    fun classify(ref: Reference, inherited: Boolean = false): String {
        if (androidNamespaces.any { ref.owner.startsWith(it) }) return "Android"
        val array = ref.owner.startsWith('[')
        if (array && ref.member == "clone()Ljava/lang/Object;") return "JDK"
        val root = supplied(if (array) "java/lang/Object" else ref.owner) ?: return "Missing class"
        if (ref.member.isEmpty()) return root.provider
        val pending = ArrayDeque<ClassFile>()
        val visited = mutableSetOf<String>()
        pending.add(root.type)
        while (pending.isNotEmpty()) {
            val type = pending.removeFirst()
            if (!visited.add(type.name)) continue
            val publicOnly = array || root.type.isInterface && type !== root.type
            if (type.declares(ref.member, inherited || array || type !== root.type, publicOnly)) return root.provider
            if (ref.member.startsWith("<init>")) break
            for (parent in type.parents) supplied(parent)?.let { pending.add(it.type) }
        }
        return "Missing member"
    }
}

internal fun inventory(bytes: ByteArray, names: MutableSet<String> = mutableSetOf()): Map<Reference, String> {
    val classes = readJar(bytes)
    names += classes.keys
    val host = HostApi()
    val external = mutableSetOf<Reference>()
    val results = mutableMapOf<Reference, String>()
    for (type in classes.values) {
        for (value in type.strings) {
            results[Reference(value)] = if (value == RuntimePackage.REGISTRATION) "Runtime registration" else "Possible dynamic lookup"
        }
        for (ref in type.references) {
            if (ref.owner !in classes) external += ref
            else if (ref.member.isNotEmpty()) {
                val found = inheritedReference(ref, classes, host)
                if (found == null) continue
                if (found.owner in classes) results[found] = "Missing member" else external += found
            }
        }
    }
    for (ref in external) {
        check(results.put(ref, host.classify(ref)) == null)
    }
    check(results.keys.containsAll(external))
    return results
}

// A call compiled against a subclass in the JAR can still require an inherited host method.
private fun inheritedReference(ref: Reference, classes: Map<String, ClassFile>, host: HostApi): Reference? {
    val pending = ArrayDeque<String>()
    val visited = mutableSetOf<String>()
    val candidates = mutableListOf<Reference>()
    pending.add(ref.owner)
    while (pending.isNotEmpty()) {
        val owner = pending.removeFirst()
        if (!visited.add(owner)) continue
        val type = classes[owner]
        if (type == null) candidates += ref.copy(owner = owner)
        else {
            if (type.declares(ref.member, inherited = owner != ref.owner)) return null
            if (!ref.member.startsWith("<init>")) pending.addAll(type.parents)
        }
    }
    return candidates.firstOrNull { !host.classify(it, inherited = true).startsWith("Missing") }
        ?: candidates.firstOrNull { host.classify(it).startsWith("Missing") } ?: ref
}

internal fun writeReport(path: Path, results: Map<String, Map<Reference, String>>) {
    Files.newBufferedWriter(path).use { out ->
        out.appendLine("# Unique external references per JAR. A clean static scan cannot rule out reflective lookups.")
        out.appendLine("# JDK references resolve on the host test JVM (JDK 21). Availability at Renkan's Android API level is unchecked.")
        out.appendLine("# Android means a package prefix match only. The scan does not check whether a class or member exists at any Android API level.")
        out.appendLine("# Class-like string constants are possible dynamic lookups, not evidence of invocation.")
        out.appendLine("jar\tclassification\towner\tmember")
        for ((jar, rows) in results) {
            for ((ref, provider) in rows.toSortedMap(compareBy(Reference::owner, Reference::member))) {
                out.appendLine("$jar\t$provider\t${ref.owner}\t${ref.member}")
            }
        }
    }
}
