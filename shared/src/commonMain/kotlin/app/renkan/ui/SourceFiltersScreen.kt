package app.renkan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.renkan.source.Browsing
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.SourceFilter
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.named
import app.renkan.source.steps
import app.renkan.source.value
import app.renkan.source.with

private class PlacedFilter(val path: List<FilterStep>, val filter: SourceFilter) {
    val depth: Int get() = path.size - 1
}

/** These and what is in their groups, in the order shown. */
private fun List<SourceFilter>.placed(above: List<FilterStep> = emptyList()): List<PlacedFilter> = steps { it.name }.flatMap { (step, filter) ->
    val path = above + step
    listOf(PlacedFilter(path, filter)) + if (filter is SourceFilter.Group) filter.filters.placed(path) else emptyList()
}

/** What the next search of [browsing]'s source is narrowed with. */
@Composable
internal fun SourceFiltersScreen(browsing: Browsing, state: SourcesState, sources: Sources, onBack: () -> Unit, onSearch: () -> Unit) {
    val offered = browsing.offers?.filters
    val placed = remember(offered) { offered.orEmpty().placed() }
    val current = remember(browsing.filters) { browsing.filters.associate { it.path to it.value } }
    // Only once the source said what it offers.
    val missing = remember(offered, browsing.filters) { if (offered == null) emptyList() else placed.mapTo(HashSet()) { it.path }.let { paths -> browsing.filters.filter { it.path !in paths } } }
    var resets by remember { mutableIntStateOf(0) }
    SourceList("Filters", "Back to the list", onBack, state, sources) {
        item(key = "actions") {
            Row(Modifier.repositoryContent(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onSearch) { Text("Search with these") }
                TextButton(
                    onClick = {
                        resets++
                        sources.choose(emptyList())
                    },
                    enabled = browsing.filters.isNotEmpty(),
                ) { Text("Reset") }
            }
        }
        item(key = "limits") {
            Explanation("Filters the extension loads from your server, such as its libraries or genres, may be missing. Renkan gives extensions no place to keep them.")
        }
        if (offered == null) {
            item(key = "loading") { Column(Modifier.repositoryContent()) { browsing.offersProblem?.let { FiltersProblem(it, sources) } ?: Asking() } }
        }
        if (missing.isNotEmpty()) {
            item(key = "missing") { Explanation("The source no longer offers: ${missing.joinToString { it.path.last().name }}. Reset the filters to search again.") }
        }
        itemsIndexed(placed) { _, at ->
            key(resets) { Filter(at, current[at.path] ?: at.filter.value) { value -> sources.choose(sources.state.value.browsing?.filters.orEmpty().with(at.path, at.filter, value)) } }
        }
    }
}

@Composable
private fun Filter(at: PlacedFilter, value: FilterValue?, onChange: (FilterValue) -> Unit) {
    val place = Modifier.repositoryContent().padding(start = INDENT * at.depth.coerceAtMost(MAX_INDENTS))
    when (val filter = at.filter) {
        is SourceFilter.Heading ->
            if (filter.name.isBlank()) HorizontalDivider(place) else Text(filter.name, place, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        is SourceFilter.Group -> Text(filter.name, place.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        is SourceFilter.Toggle -> {
            val on = (value as? FilterValue.Toggle)?.on == true
            Row(
                place.toggleable(on, role = Role.Checkbox) { onChange(FilterValue.Toggle(it)) }.heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(on, onCheckedChange = null)
                Text(filter.name, style = MaterialTheme.typography.bodyLarge)
            }
        }
        is SourceFilter.Text -> {
            var text by remember { mutableStateOf((value as? FilterValue.Text)?.text.orEmpty()) }
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it.take(MAX_TYPED)
                    onChange(FilterValue.Text(text))
                },
                modifier = place,
                label = { Text(filter.name) },
                singleLine = true,
            )
        }
        is SourceFilter.Include -> OneOf(filter.name, RULES, value, place, onChange)
        is SourceFilter.Select -> OneOf(filter.name, filter.options.named().map { FilterValue.Option(it) to it.name }, value, place, onChange)
        is SourceFilter.Sort -> {
            val orders = filter.options.named().flatMap { option ->
                listOf(FilterValue.Sort(option, true) to "${option.name}, ascending", FilterValue.Sort(option, false) to "${option.name}, descending")
            }
            OneOf(filter.name, orders, value, place, onChange)
        }
    }
}

/** The one of [values] chosen, which opens all of them. */
@Composable
private fun OneOf(name: String, values: List<Pair<FilterValue, String>>, chosen: FilterValue?, modifier: Modifier, onChange: (FilterValue) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    Column(modifier.clickable(onClickLabel = "Change") { choosing = true }.heightIn(min = 48.dp).padding(vertical = 8.dp)) {
        Text(name, style = MaterialTheme.typography.bodyLarge)
        Text(values.firstOrNull { it.first == chosen }?.second ?: "Not set", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(name) },
            text = {
                LazyColumn {
                    itemsIndexed(values) { _, (value, label) ->
                        Row(
                            Modifier.fillParentMaxWidth().selectable(value == chosen, role = Role.RadioButton) {
                                choosing = false
                                onChange(value)
                            }.heightIn(min = 48.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(value == chosen, onClick = null)
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
        )
    }
}

private val RULES = listOf(
    FilterValue.Include(IncludeRule.Ignore) to "Doesn't matter",
    FilterValue.Include(IncludeRule.Include) to "Include",
    FilterValue.Include(IncludeRule.Exclude) to "Exclude",
)
private val INDENT: Dp = 16.dp
private const val MAX_INDENTS = 3
private const val MAX_TYPED = 500
