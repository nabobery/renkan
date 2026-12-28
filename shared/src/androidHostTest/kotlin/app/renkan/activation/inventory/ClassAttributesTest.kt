package app.renkan.activation.inventory

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class GenericOnly
private class MethodOnly
private class AnnotationOnly
private enum class Choice { One }
private annotation class Nested(val types: Array<KClass<*>>)
private annotation class Marker(val choice: Choice, val nested: Nested)
private class DefaultOnly
private annotation class WithDefault(val type: KClass<*> = DefaultOnly::class)

private class WithAttributes {
    @JvmField val values: List<GenericOnly>? = null
    fun <T> read(): Map<T, MethodOnly> = emptyMap()
    fun consume(@Marker(Choice.One, Nested([AnnotationOnly::class])) value: String) = value
}

class ClassAttributesTest {
    private val pkg = "app/renkan/activation/inventory"
    private val compiled = "$pkg/WithAttributes"

    @Test
    fun includesTypesFoundOnlyInGenericSignatures() {
        val compiledTypes = scanCompiled()
        assertEquals("Missing class", compiledTypes[Reference("$pkg/GenericOnly")])
        assertEquals("Missing class", compiledTypes[Reference("$pkg/MethodOnly")])
        val signature = "<T:Ljava/lang/Object;>Lsample/Outer<TT;>.Inner<+[Lsample/Bound;>;"
        val result = scan(attribute("Signature", signature) { writeShort(6) })
        for (name in listOf("sample/Outer", "sample/Outer\$Inner", "sample/Bound")) {
            assertEquals("Missing class", result[Reference(name)], name)
        }
    }

    @Test
    fun includesParameterAnnotationsAndNestedEnumAndClassValues() {
        val result = scanCompiled()
        for (name in listOf("AnnotationOnly", "Marker", "Nested", "Choice")) {
            assertEquals("Missing class", result[Reference("$pkg/$name")], name)
        }
    }

    @Test
    fun includesTypesFoundOnlyInAnnotationDefaults() {
        val result = scanCompiled("$pkg/WithDefault")
        assertEquals("Missing class", result[Reference("$pkg/DefaultOnly")])
    }

    @Test
    fun refusesTypeAnnotationsRatherThanOmittingTheirTypes() {
        for (name in listOf("RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations")) {
            assertFailsWith<InventoryRefusal>(name) { scan(attribute(name) { writeShort(0) }) }
        }
    }

    @Test
    fun includesBinaryAnnotationsAndLeavesAnUnannotatedClassUnchanged() {
        val plain = mapOf(Reference("java/lang/Object") to "JDK")
        assertEquals(plain, scan(attribute()))
        val annotated = attribute("RuntimeInvisibleAnnotations", "Lsample/Hidden;") {
            writeShort(1)
            writeShort(6)
            writeShort(0)
        }
        assertEquals(plain + (Reference("sample/Hidden") to "Missing class"), scan(annotated))
    }

    @Test
    fun rejectsMalformedAndDeeplyNestedSignatures() {
        for (signature in listOf("Lbroken", "L../Bad;", "LBad<>;", "Ljava/lang/Object;!", "LFoo<" + "[".repeat(100) + "I>;")) {
            val bad = attribute("Signature", signature) { writeShort(6) }
            assertFailsWith<InventoryRefusal>(signature) { scan(bad) }
        }
        assertFailsWith<InventoryRefusal> { scan(attribute("Signature", "Ljava/lang/Object;") { writeInt(6) }) }
    }

    @Test
    fun boundsSignatureArgumentsEvenWhenTheyHaveNoClassNames() {
        val wildcards = "Lsample/List<" + "*".repeat(2000) + ">;"
        assertFailsWith<InventoryRefusal> { scan(attribute("Signature", wildcards) { writeShort(6) }) }
    }

    @Test
    fun rejectsTruncatedOversizedAndDeeplyNestedAnnotationBodies() {
        fun annotated(body: DataOutputStream.() -> Unit) = attribute("RuntimeVisibleAnnotations", "Lsample/Tag;", "value") {
            writeShort(1)
            writeShort(6)
            writeShort(1)
            writeShort(7)
            body()
        }
        assertFailsWith<InventoryRefusal> { scan(annotated { writeByte('c'.code) }) }
        assertFailsWith<InventoryRefusal> { scan(annotated { writeByte('!'.code) }) }
        assertFailsWith<InventoryRefusal> {
            scan(annotated {
                writeByte('['.code)
                writeShort(65535)
                repeat(65535) { writeByte('s'.code); writeShort(7) }
            })
        }
        assertFailsWith<InventoryRefusal> {
            scan(annotated {
                repeat(100) { writeByte('['.code); writeShort(1) }
                writeByte('s'.code)
                writeShort(7)
            })
        }
    }

    private fun scanCompiled(name: String = compiled) =
        scan(checkNotNull(javaClass.getResourceAsStream("/$name.class")).use { it.readBytes() }, name)

    private fun scan(bytes: ByteArray, name: String = "sample/Fixture"): Map<Reference, String> {
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("$name.class"))
            zip.write(bytes)
        }
        return inventory(archive.toByteArray())
    }

    private fun attribute(
        name: String? = null,
        vararg symbols: String,
        body: DataOutputStream.() -> Unit = {},
    ): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.writeInt(0xcafebabe.toInt())
            data.writeInt(61)
            data.writeShort(5 + if (name == null) 0 else 1 + symbols.size)
            fun utf(value: String) {
                data.writeByte(1)
                data.writeUTF(value)
            }
            for ((index, type) in listOf("sample/Fixture", "java/lang/Object").withIndex()) {
                utf(type)
                data.writeByte(7)
                data.writeShort(1 + 2 * index)
            }
            if (name != null) utf(name)
            symbols.forEach(::utf)
            data.writeShort(0x21)
            data.writeShort(2)
            data.writeShort(4)
            repeat(3) { data.writeShort(0) }
            data.writeShort(if (name == null) 0 else 1)
            if (name != null) {
                val content = ByteArrayOutputStream()
                DataOutputStream(content).use(body)
                data.writeShort(5)
                data.writeInt(content.size())
                content.writeTo(data)
            }
        }
        return output.toByteArray()
    }
}
