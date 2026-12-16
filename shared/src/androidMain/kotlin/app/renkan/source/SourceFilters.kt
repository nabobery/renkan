package app.renkan.source

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

/** Describes the filters of a source and sets them as chosen, in the process its code runs in. */
internal object SourceFilters {

    fun describe(filters: List<*>, depth: Int = SourceWire.MAX_DEPTH): List<SourceFilter> {
        if (depth == 0) throw SourceFailure(SourceProblem.Unsupported, "The source's filters go too deep.")
        return filters.filterIsInstance<Filter<*>>().map { filter ->
            val name = filter.label()
            when (filter) {
                is Filter.Header, is Filter.Separator -> SourceFilter.Heading(name)
                is Filter.Select<*> -> SourceFilter.Select(name, filter.values.map { it.toString().short() }, filter.state)
                is Filter.Text -> SourceFilter.Text(name, filter.state.short())
                is Filter.CheckBox -> SourceFilter.Toggle(name, filter.state)
                is Filter.TriState -> SourceFilter.Include(name, IncludeRule.entries.getOrElse(filter.state) { IncludeRule.Ignore })
                is Filter.Sort -> SourceFilter.Sort(name, filter.values.map { it.short() }, filter.state?.let { SortOrder(it.index, it.ascending) })
                is Filter.Group<*> -> SourceFilter.Group(name, describe(filter.state, depth - 1))
            }
        }
    }

    /**
     * Runs [search] with the filters of [source] set to [choices], and then sets them back.
     *
     * @throws SourceFailure with [SourceProblem.FiltersChanged] when the source does not have them.
     */
    suspend fun <T> narrowed(source: Source, choices: List<FilterChoice>, search: suspend (FilterList) -> T): T {
        val filters = source.getFilterList()
        val changes = changes(filters, choices) ?: throw SourceFailure(SourceProblem.FiltersChanged)
        changes.forEach { it.make() }
        try {
            return search(filters)
        } finally {
            changes.asReversed().forEach { it.undo() }
        }
    }

    private class Change<T>(private val filter: Filter<T>, private val value: T) {
        private val before = filter.state

        fun make() { filter.state = value }
        fun undo() { filter.state = before }
    }

    private fun changes(filters: FilterList, choices: List<FilterChoice>): List<Change<*>>? = choices.map { choice ->
        find(filters, choice.path)?.let { change(it, choice.value) } ?: return null
    }

    private fun find(filters: List<*>, path: List<FilterStep>): Filter<*>? {
        val found = filters.filterIsInstance<Filter<*>>().steps { it.label() }.firstOrNull { it.first == path.firstOrNull() }?.second ?: return null
        return if (path.size == 1) found else (found as? Filter.Group<*>)?.let { find(it.state, path.drop(1)) }
    }

    private fun change(filter: Filter<*>, value: FilterValue): Change<*>? = when (value) {
        is FilterValue.Option -> (filter as? Filter.Select<*>)?.let { select -> select.values.map { it.toString().short() }.at(value.option)?.let { Change(select, it) } }
        is FilterValue.Text -> (filter as? Filter.Text)?.let { Change(it, value.text) }
        is FilterValue.Toggle -> (filter as? Filter.CheckBox)?.let { Change(it, value.on) }
        is FilterValue.Include -> (filter as? Filter.TriState)?.let { Change(it, value.rule.ordinal) }
        is FilterValue.Sort -> (filter as? Filter.Sort)?.let { sort ->
            sort.values.map { it.short() }.at(value.option)?.let { Change<Filter.Sort.Selection?>(sort, Filter.Sort.Selection(it, value.ascending)) }
        }
    }

    private fun List<String>.at(option: FilterStep): Int? = named().indexOf(option).takeIf { it >= 0 }
    private fun Filter<*>.label() = name.short()
    private fun String.short() = take(SourceWire.MAX_TEXT)
}
