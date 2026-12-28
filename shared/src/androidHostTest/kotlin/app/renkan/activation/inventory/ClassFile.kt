package app.renkan.activation.inventory

import app.renkan.activation.RuntimePackage
import java.io.DataInputStream
import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc

internal data class Reference(val owner: String, val member: String = "")

private const val ACC_PUBLIC = 0x0001
private const val ACC_PROTECTED = 0x0004
private const val ACC_STATIC = 0x0008
private const val ACC_VARARGS = 0x0080
private const val ACC_NATIVE = 0x0100
private const val ACC_INTERFACE = 0x0200

internal class ClassFile(
    val name: String,
    val parents: List<String>,
    val isInterface: Boolean,
    private val members: Map<String, Int>,
    val references: Set<Reference>,
    val strings: Set<String>,
) {
    fun declares(member: String, inherited: Boolean, publicOnly: Boolean = false): Boolean {
        val flags = members[member]
        if (flags != null) {
            if (publicOnly && flags and ACC_PUBLIC == 0) return false
            if (inherited && member.startsWith("<init>(")) return false
            return !(inherited && isInterface && flags and ACC_STATIC != 0 && '(' in member)
        }
        if (name != "java/lang/invoke/MethodHandle" && name != "java/lang/invoke/VarHandle") return false
        if ('(' !in member) return false
        val prefix = member.substringBefore('(') + "([Ljava/lang/Object;)"
        return members.any { (signature, access) ->
            access and ACC_NATIVE != 0 && access and ACC_VARARGS != 0 && signature.startsWith(prefix)
        }
    }
}

// Their target_info and type_path layouts, including the copies inside Code, are not parsed.
private val typeAnnotations = setOf("RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations")

private val binaryName = Regex("""[a-zA-Z_$][\w$]*(?:\.[a-zA-Z_$][\w$]*)+""")

// Many pool entries can reuse a single long name or descriptor.
internal class SymbolBudget {
    private var remaining = 32 * 1024 * 1024

    fun charge(value: String) {
        remaining -= value.length + 1
        accept(remaining >= 0, "Symbol expansion")
    }
}

private fun signature(name: String, descriptor: String) =
    if (descriptor.startsWith('(')) name + descriptor else "$name:$descriptor"

internal fun readClass(bytes: ByteArray, budget: SymbolBudget = SymbolBudget(), supplied: Boolean = false): ClassFile {
    val input = DataInputStream(bytes.inputStream())
    fun u2() = input.readUnsignedShort()
    accept(input.readInt() == 0xcafebabe.toInt(), "Class magic")
    val minor = u2()
    val major = u2()
    accept(major in 45..65 && (minor == 0 || major == 45 && minor <= 3), "Class version")

    val count = u2()
    accept(count in 2..(input.available() / 3 + 1), "Pool size")
    val tags = IntArray(count)
    val first = IntArray(count)
    val second = IntArray(count)
    val text = arrayOfNulls<String>(count)
    var index = 1
    while (index < count) {
        val tag = input.readUnsignedByte()
        tags[index] = tag
        when (tag) {
            1 -> text[index] = input.readUTF()
            3, 4 -> input.readInt()
            5, 6 -> {
                input.readLong()
                accept(++index < count, "Wide constant")
            }
            7, 8, 16, 19, 20 -> first[index] = u2()
            9, 10, 11, 12, 17, 18 -> {
                first[index] = u2()
                second[index] = u2()
            }
            15 -> {
                first[index] = input.readUnsignedByte()
                second[index] = u2()
            }
            else -> throw InventoryRefusal("Constant tag")
        }
        index++
    }

    fun tag(i: Int) = tags.getOrNull(i) ?: throw InventoryRefusal("Pool index")
    fun utf(i: Int) = text.getOrNull(i) ?: throw InventoryRefusal("Expected UTF-8")
    fun symbol(i: Int): String = utf(i).also { value ->
        budget.charge(value)
        accept(value.length in 1..4096 && value.none { it.isISOControl() }, "Symbol")
    }
    val refs = mutableSetOf<Reference>()
    val strings = mutableSetOf<String>()
    fun type(name: String) {
        accept(name.length <= 1024 && name.split('/').all { it.isNotEmpty() && it.none { c -> c in ".;[\\:" } }, "Internal name")
        if (!supplied) refs += Reference(name)
    }
    fun descriptor(value: String, method: Boolean) {
        if (method) MethodTypeDesc.ofDescriptor(value)
        else accept(ClassDesc.ofDescriptor(value).descriptorString() != "V", "Void field")
        var at = value.indexOf('L')
        while (at >= 0) {
            val end = value.indexOf(';', at)
            accept(end > at, "Type descriptor")
            type(value.substring(at + 1, end))
            at = value.indexOf('L', end + 1)
        }
    }

    fun className(i: Int, allowArray: Boolean = false): String {
        accept(tag(i) == 7, "Expected class")
        val name = symbol(first[i])
        if (allowArray && name.startsWith('[')) descriptor(name, false) else type(name)
        return name
    }

    for (i in 1 until count) {
        val a = first[i]
        val b = second[i]
        when (tags[i]) {
            7 -> className(i, allowArray = true)
            8 -> {
                val value = utf(a)
                if (!supplied && (value == RuntimePackage.REGISTRATION || value.length <= 512 && binaryName.matches(value))) {
                    strings += value
                }
            }
            9, 10, 11 -> {
                val owner = className(a, allowArray = tags[i] == 10)
                accept(tag(b) == 12, "Member type")
                val name = symbol(first[b])
                val desc = symbol(second[b])
                accept(desc.startsWith('(') == (tags[i] != 9), "Member descriptor")
                if (!supplied) refs += Reference(owner, signature(name, desc))
            }
            12 -> {
                symbol(a)
                val desc = symbol(b)
                descriptor(desc, desc.startsWith('('))
            }
            15 -> accept(when (a) {
                in 1..4 -> tag(b) == 9
                5, 8 -> tag(b) == 10
                6, 7 -> tag(b) == 10 || major >= 52 && tag(b) == 11
                9 -> tag(b) == 11
                else -> false
            }, "Method handle")
            16 -> descriptor(symbol(a), true)
            17, 18 -> accept(tag(b) == 12 && symbol(second[b]).startsWith('(') == (tags[i] == 18), "Dynamic type")
            1 -> accept(supplied || text[i] !in typeAnnotations, "Type annotations")
            19, 20 -> utf(a)
        }
    }

    fun attributes(owner: AttributeOwner) {
        repeat(u2()) {
            val attribute = utf(u2())
            val size = input.readInt()
            accept(size in 0..input.available(), "Attribute size")
            when (if (supplied) null else attribute) {
                "Signature" -> {
                    accept(size == 2, "Signature size")
                    GenericSignature(symbol(u2())) { name ->
                        budget.charge(name)
                        type(name)
                    }.read(owner)
                }
                "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations",
                "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                    val parameters = "Parameter" in attribute
                    accept(!parameters || owner == AttributeOwner.Method, "Parameter annotation location")
                    val body = DataInputStream(input.readNBytes(size).inputStream())
                    AnnotationReader(body, ::tag, ::symbol) { descriptor(it, false) }.read(parameters)
                }
                "AnnotationDefault" -> {
                    accept(owner == AttributeOwner.Method, "Annotation default location")
                    val body = DataInputStream(input.readNBytes(size).inputStream())
                    AnnotationReader(body, ::tag, ::symbol) { descriptor(it, false) }.readDefault()
                }
                else -> input.skipNBytes(size.toLong())
            }
        }
    }
    val isInterface = u2() and ACC_INTERFACE != 0
    val name = className(u2())
    val parents = buildList {
        val parent = u2()
        if (parent != 0) add(className(parent))
        repeat(u2()) { add(className(u2())) }
    }
    val members = mutableMapOf<String, Int>()
    for (kind in listOf(AttributeOwner.Field, AttributeOwner.Method)) {
        repeat(u2()) {
            val flags = u2()
            val member = symbol(u2())
            val desc = symbol(u2())
            descriptor(desc, kind == AttributeOwner.Method)
            if (!supplied || flags and (ACC_PUBLIC or ACC_PROTECTED) != 0) members[signature(member, desc)] = flags
            attributes(kind)
        }
    }
    attributes(AttributeOwner.Class)
    accept(input.available() == 0, "Trailing class bytes")
    return ClassFile(name, parents, isInterface, members, refs, strings)
}
