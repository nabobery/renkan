package app.renkan.backup

private const val STRING = "java.lang.String"
private const val INTEGER = "java.lang.Integer"
private const val BOOLEAN = "java.lang.Boolean"

internal fun validateFilterList(text: String, budget: RecordBudget, onText: (String) -> Unit = {}) {
    val input = DocumentInput(text.encodeToByteArray(), budget.ensureActive)
    val cursor = JsonCursor(input, budget, maxDepth = 7, maxTextBytes = 256)
    SearchFilters(cursor, budget, onText).array()
    cursor.finish()
}

private fun expectShape(valid: Boolean) {
    if (!valid) malformed(DocumentFault.Structure)
}

/** Keys may arrive in any order. Retain only what is needed to check the current node when it closes. */
private class SearchFilters(private val json: JsonCursor, private val budget: RecordBudget, private val onText: (String) -> Unit) {
    private var nodes = 0

    fun array() {
        json.beginArray()
        while (json.hasNext()) node()
    }

    private fun text(): String {
        budget.add()
        val value = json.text()
        if (value.any { it.isISOControl() }) throw TextLimitExceeded(isKey = false)
        onText(value)
        return value
    }

    private fun node() {
        budget.add()
        expectShape(++nodes <= 128)
        json.beginObject()
        var kind: String? = null
        var named = false
        var mapped = false
        var stateClass: String? = null
        var state: State? = null
        var options: Int? = null
        while (true) {
            val key = json.nextKey() ?: break
            budget.add()
            when (key) {
                "_type" -> kind = text()
                "name" -> {
                    text()
                    named = true
                }
                "_cmaps" -> {
                    stateClass = mappings()
                    mapped = true
                }
                "values" -> options = options()
                "state" -> state = state()
                else -> malformed(DocumentFault.BadKey)
            }
        }
        expectShape(named && mapped)
        val scalar = (state as? State.Scalar)?.value
        val valid = when (kind) {
            "HEADER", "SEPARATOR" -> state == null && options == null && stateClass == null
            "CHECKBOX" -> stateClass == BOOLEAN && options == null && (scalar == "true" || scalar == "false")
            "TRISTATE" -> stateClass == INTEGER && options == null && (scalar == "0" || scalar == "1" || scalar == "2")
            "SELECT" -> {
                val index = scalar?.toIntOrNull()
                stateClass == INTEGER && index != null && scalar == index.toString() && options != null && index in 0 until options
            }
            "GROUP" -> state == State.Children && options == null && stateClass == null
            "SORT" -> stateClass == null && options != null &&
                (state == State.Empty || state is State.Selection && state.index in 0 until options.toLong())
            else -> false
        }
        expectShape(valid)
    }

    private fun mappings(): String? {
        var name = false
        var state: String? = null
        json.beginObject()
        while (true) {
            when (json.nextKey() ?: break) {
                "name" -> name = text() == STRING
                "state" -> state = text()
                else -> malformed(DocumentFault.BadKey)
            }
        }
        expectShape(name)
        return state
    }

    private fun options(): Int {
        var size = 0
        json.beginArray()
        while (json.hasNext()) {
            expectShape(++size <= 64)
            text()
        }
        return size
    }

    private sealed interface State {
        object Children : State
        object Empty : State
        class Selection(val index: Long) : State
        class Scalar(val value: String) : State
    }

    private fun state(): State = when (json.type()) {
        ValueType.Array -> {
            array()
            State.Children
        }
        ValueType.Null -> {
            json.skip()
            State.Empty
        }
        ValueType.Text -> State.Scalar(text())
        ValueType.Object -> selection()
        else -> malformed(DocumentFault.Structure)
    }

    private fun selection(): State.Selection {
        var index: Long? = null
        var direction = false
        json.beginObject()
        while (true) {
            when (json.nextKey() ?: break) {
                "index" -> {
                    expectShape(json.type() == ValueType.Integer)
                    index = json.integer()
                }
                "ascending" -> {
                    expectShape(json.type() == ValueType.Boolean)
                    json.boolean()
                    direction = true
                }
                else -> malformed(DocumentFault.BadKey)
            }
        }
        expectShape(direction)
        return State.Selection(index ?: malformed(DocumentFault.Structure))
    }
}
