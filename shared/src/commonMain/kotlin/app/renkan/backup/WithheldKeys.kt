package app.renkan.backup

import app.renkan.library.storage.MergeTooLargeException

/** Bounds both retained trie nodes and character comparisons across all exclusion passes. */
internal class WithheldKeys(private val maxNodes: Int, private var steps: Long, private val active: () -> Unit) {
    private class Node {
        val children = mutableMapOf<Char, Node>()
        var terminal = false
    }

    private val exact = Node()
    private val origins = Node()
    private var nodes = 0

    fun add(key: String) {
        if (key.startsWith("https://", ignoreCase = true) || key.startsWith("http://", ignoreCase = true)) {
            val start = key.indexOf(':') + 3
            val end = key.indexOfAny(charArrayOf('/', '?', '#'), start).let { if (it < 0) key.length else it }
            if (end > start) {
                insert(origins, key, end)
                return
            }
        }
        insert(exact, key, key.length)
    }

    private fun insert(root: Node, key: String, end: Int) {
        var node = root
        for (index in 0 until end) {
            step()
            if (node.terminal) return
            node = node.children.getOrPut(character(root, key[index])) {
                if (nodes >= maxNodes) throw MergeTooLargeException()
                nodes++
                Node()
            }
        }
        node.terminal = true
    }

    fun clean(text: String?): Boolean {
        if (text == null) return true
        return !contains(exact, text) && !contains(origins, text)
    }

    private fun contains(root: Node, text: String): Boolean {
        if (root.children.isEmpty()) return false
        for (start in text.indices) {
            var node = root
            for (index in start until text.length) {
                step()
                node = node.children[character(root, text[index])] ?: break
                if (node.terminal) return true
            }
        }
        return false
    }

    private fun character(root: Node, value: Char): Char =
        if (root === origins && value in 'A'..'Z') value.lowercaseChar() else value

    private fun step() {
        if (steps <= 0) throw MergeTooLargeException()
        if (--steps % 1024L == 0L) active()
    }
}
