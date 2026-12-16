package app.renkan.source

/** What a source offers beside its popular titles and a search by text. [latest] is whether it lists what is new. */
data class SourceAbilities(val latest: Boolean, val filters: List<SourceFilter>)

/** A choice a source offers for narrowing a search, with the value it has unless the person changes it. */
sealed interface SourceFilter {
    val name: String

    /** Text between filters, or a line when it has none. */
    data class Heading(override val name: String) : SourceFilter
    data class Select(override val name: String, val options: List<String>, val chosen: Int) : SourceFilter
    data class Text(override val name: String, val text: String) : SourceFilter
    data class Toggle(override val name: String, val on: Boolean) : SourceFilter
    data class Include(override val name: String, val rule: IncludeRule) : SourceFilter

    /** [chosen] is null when the source sorts as it likes. */
    data class Sort(override val name: String, val options: List<String>, val chosen: SortOrder?) : SourceFilter
    data class Group(override val name: String, val filters: List<SourceFilter>) : SourceFilter
}

data class SortOrder(val index: Int, val ascending: Boolean)

/** Whether titles with something are wanted. */
enum class IncludeRule { Ignore, Include, Exclude }

/**
 * One filter among those beside it, or one option among a filter's: the one called [name] that
 * comes after [earlier] others of that name, when there were [among] of them. With another number
 * of them, nothing tells which one it was.
 */
data class FilterStep(val name: String, val earlier: Int = 0, val among: Int = 1)

/**
 * What the person set the filter at [path] to, from the outermost group inwards. Sources change
 * their filters, so a choice names its filter and option instead of counting them. One that no
 * longer fits is never applied to something else.
 */
data class FilterChoice(val path: List<FilterStep>, val value: FilterValue)

sealed interface FilterValue {
    data class Option(val option: FilterStep) : FilterValue
    data class Text(val text: String) : FilterValue
    data class Toggle(val on: Boolean) : FilterValue
    data class Include(val rule: IncludeRule) : FilterValue
    data class Sort(val option: FilterStep, val ascending: Boolean) : FilterValue
}

/** What this filter is set to unless the person changes it, or null when it has nothing to set. */
val SourceFilter.value: FilterValue?
    get() = when (this) {
        is SourceFilter.Select -> options.named().getOrNull(chosen)?.let(FilterValue::Option)
        is SourceFilter.Text -> FilterValue.Text(text)
        is SourceFilter.Toggle -> FilterValue.Toggle(on)
        is SourceFilter.Include -> FilterValue.Include(rule)
        is SourceFilter.Sort -> chosen?.let { order -> options.named().getOrNull(order.index)?.let { FilterValue.Sort(it, order.ascending) } }
        is SourceFilter.Heading, is SourceFilter.Group -> null
    }

/** These choices with [filter], which is at [path], set to [value]. One set back to what it was is no choice. */
fun List<FilterChoice>.with(path: List<FilterStep>, filter: SourceFilter, value: FilterValue): List<FilterChoice> {
    val others = filterNot { it.path == path }
    return if (value == filter.value) others else others + FilterChoice(path, value)
}

/** Each of these with what names it here. */
fun <T> List<T>.steps(name: (T) -> String): List<Pair<FilterStep, T>> {
    val among = groupingBy(name).eachCount()
    val seen = HashMap<String, Int>()
    return map { item ->
        val called = name(item)
        val earlier = seen[called] ?: 0
        seen[called] = earlier + 1
        FilterStep(called, earlier, among.getValue(called)) to item
    }
}

/** What names each of these options. */
fun List<String>.named(): List<FilterStep> = steps { it }.map { it.first }
