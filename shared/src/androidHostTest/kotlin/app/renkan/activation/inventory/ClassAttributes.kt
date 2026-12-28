package app.renkan.activation.inventory

import java.io.DataInputStream

internal enum class AttributeOwner { Class, Field, Method }

private const val MAX_DEPTH = 32

internal class GenericSignature(private val text: String, private val type: (String) -> Unit) {
    private var at = 0
    private var remaining = 1024

    private fun countElement() {
        accept(--remaining >= 0, "Signature element count")
    }

    fun read(owner: AttributeOwner) {
        if (owner != AttributeOwner.Field && take('<')) {
            do {
                identifier()
                expect(':')
                if (peek() in "LT[") reference(0)
                while (take(':')) reference(0)
            } while (!take('>'))
        }
        when (owner) {
            AttributeOwner.Field -> reference(0)
            AttributeOwner.Class -> {
                classType(0)
                while (at < text.length) classType(0)
            }
            AttributeOwner.Method -> {
                expect('(')
                while (!take(')')) javaType(0)
                if (!take('V')) javaType(0)
                while (take('^')) {
                    if (peek() == 'T') variable() else classType(0)
                }
            }
        }
        accept(at == text.length, "Trailing signature")
    }

    private fun javaType(depth: Int) {
        if (peek() in "BCDFIJSZ") {
            countElement()
            at++
        } else reference(depth)
    }

    private fun reference(depth: Int) {
        accept(depth <= MAX_DEPTH, "Signature depth")
        when (peek()) {
            'L' -> classType(depth)
            'T' -> variable()
            '[' -> {
                at++
                javaType(depth + 1)
            }
            else -> throw InventoryRefusal("Reference signature")
        }
    }

    private fun variable() {
        expect('T')
        identifier()
        expect(';')
    }

    private fun classType(depth: Int) {
        expect('L')
        val start = at
        identifier()
        while (take('/')) identifier()
        var name = text.substring(start, at)
        while (true) {
            type(name)
            if (take('<')) {
                do {
                    if (take('*')) {
                        countElement()
                    } else {
                        if (!take('+')) take('-')
                        reference(depth + 1)
                    }
                } while (!take('>'))
            }
            if (!take('.')) break
            val inner = at
            identifier()
            name += "$" + text.substring(inner, at)
        }
        expect(';')
    }

    private fun identifier() {
        val start = at
        while (at < text.length && text[at] !in ".;[/<>:") at++
        accept(at > start, "Signature identifier")
        countElement()
    }

    private fun peek() = text.getOrNull(at) ?: throw InventoryRefusal("Truncated signature")

    private fun take(c: Char): Boolean {
        if (text.getOrNull(at) != c) return false
        at++
        return true
    }

    private fun expect(c: Char) = accept(take(c), "Invalid signature")
}

internal class AnnotationReader(
    private val input: DataInputStream,
    private val tag: (Int) -> Int,
    private val symbol: (Int) -> String,
    private val descriptor: (String) -> Unit,
) {
    private var remaining = 16_384

    fun read(parameters: Boolean) {
        repeat(if (parameters) input.readUnsignedByte() else 1) {
            repeat(count()) { annotation(0) }
        }
        accept(input.available() == 0, "Trailing annotation bytes")
    }

    fun readDefault() {
        element(0)
        accept(input.available() == 0, "Trailing annotation bytes")
    }

    private fun count(): Int {
        val n = input.readUnsignedShort()
        remaining -= n
        accept(remaining >= 0, "Annotation count")
        return n
    }

    private fun objectType() {
        val value = symbol(input.readUnsignedShort())
        accept(value.startsWith('L'), "Annotation type")
        descriptor(value)
    }

    private fun annotation(depth: Int) {
        accept(depth <= MAX_DEPTH, "Annotation depth")
        objectType()
        repeat(count()) {
            symbol(input.readUnsignedShort())
            element(depth + 1)
        }
    }

    private fun element(depth: Int) {
        accept(depth <= MAX_DEPTH, "Annotation depth")
        when (input.readUnsignedByte().toChar()) {
            'B', 'C', 'I', 'S', 'Z' -> constant(3)
            'F' -> constant(4)
            'J' -> constant(5)
            'D' -> constant(6)
            's' -> constant(1)
            'e' -> {
                objectType()
                symbol(input.readUnsignedShort())
            }
            'c' -> {
                val value = symbol(input.readUnsignedShort())
                if (value != "V") descriptor(value)
            }
            '@' -> annotation(depth)
            '[' -> repeat(count()) { element(depth + 1) }
            else -> throw InventoryRefusal("Annotation element")
        }
    }

    private fun constant(expected: Int) {
        accept(tag(input.readUnsignedShort()) == expected, "Annotation constant")
    }
}
