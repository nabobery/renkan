// Based on SourceFilterDialog.kt from Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// and Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107).
// app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/browse/SourceFilterDialog.kt
// Licensed under the Apache License, Version 2.0.
// Renkan changed the groups and saved search controls to use its own filter paths and source actions.

package app.renkan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.renkan.library.storage.SavedSearch
import app.renkan.source.Browsing
import app.renkan.source.FilterStep
import app.renkan.source.FilterValue
import app.renkan.source.IncludeRule
import app.renkan.source.SourceFilter
import app.renkan.source.SourceQuery
import app.renkan.source.Sources
import app.renkan.source.SourcesState
import app.renkan.source.named
import app.renkan.source.steps
import app.renkan.source.value
import app.renkan.source.with

private val FilterStep.label: String get() = if (among == 1) name else "$name (${earlier + 1} of $among)"
private val FilterStep.key: String get() = "$earlier/$among/${name.length}:$name"

private class Option(val key: String, val value: FilterValue, val label: String)

private class PlacedFilter(val path: List<FilterStep>, val filter: SourceFilter) {
    val depth = path.size - 1
    val key: String get() = path.joinToString(separator = "", prefix = "filter:") { it.key }
    val name = path.last().label
    val initial by lazy { filter.value }
    val options by lazy {
        when (filter) {
            is SourceFilter.Select -> filter.options.named().map { Option(it.key, FilterValue.Option(it), it.label) }
            is SourceFilter.Sort -> filter.options.named().flatMap {
                listOf(
                    Option("up:${it.key}", FilterValue.Sort(it, true), "${it.label}, ascending"),
                    Option("down:${it.key}", FilterValue.Sort(it, false), "${it.label}, descending"),
                )
            }
            is SourceFilter.Include -> Rules
            else -> emptyList()
        }
    }

    fun accepts(value: FilterValue) = when (value) {
        is FilterValue.Toggle -> filter is SourceFilter.Toggle
        is FilterValue.Text -> filter is SourceFilter.Text
        else -> options.any { it.value == value }
    }
}

private fun List<SourceFilter>.placed(above: List<FilterStep> = emptyList()): List<PlacedFilter> = steps { it.name }.flatMap { (step, filter) ->
    val path = above + step
    listOf(PlacedFilter(path, filter)) + if (filter is SourceFilter.Group) filter.filters.placed(path) else emptyList()
}

private class FilterLine(val row: PlacedFilter, val option: Option? = null) {
    val key: String get() = if (option == null) row.key else "option:${row.key}:${option.key}"
}

internal class SearchSelection(browsing: Browsing, text: String) {
    val saved: SavedSearch?
    val canSave: Boolean

    init {
        val query = browsing.query as? SourceQuery.Search
        val filters = query?.filters?.toSet()
        val matches = query?.text == text && filters == browsing.filters.toSet()
        saved = if (!matches) null else browsing.saved.firstOrNull { it.query.text == text && it.query.filters.toSet() == filters }
        canSave = matches && saved == null
    }
}

@Composable
internal fun SourceFiltersScreen(
    browsing: Browsing,
    state: SourcesState,
    sources: Sources,
    onBack: () -> Unit,
    selection: SearchSelection,
    onSave: () -> Unit,
    onSavedSearch: (SourceQuery.Search) -> Unit,
    onSearch: () -> Unit,
) {
    val offered = browsing.offers?.filters
    val placed = remember(offered) { offered.orEmpty().placed().associateBy { it.path } }
    val current = remember(browsing.filters) { browsing.filters.associate { it.path to it.value } }
    val missing = remember(offered, browsing.filters) {
        if (offered == null) emptyList() else browsing.filters.filter { placed[it.path]?.accepts(it.value) != true }
    }
    var collapsed by remember { mutableStateOf(emptySet<List<FilterStep>>()) }
    var choosing by remember { mutableStateOf<List<FilterStep>?>(null) }
    val visible = remember(placed, collapsed, choosing) {
        buildList {
            for (row in placed.values) {
                if (collapsed.isNotEmpty() && (1 until row.path.size).any { row.path.subList(0, it) in collapsed }) continue
                add(FilterLine(row))
                if (row.path == choosing) row.options.forEach { add(FilterLine(row, it)) }
            }
        }
    }
    fun choose(row: PlacedFilter, value: FilterValue) {
        val visit = sources.state.value.browsing ?: return
        if (visit.source == browsing.source) sources.choose(visit.filters.with(row.path, row.filter, value))
    }
    val keyboard = Modifier.onPreviewKeyEvent {
        if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        if (choosing != null) choosing = null else onBack()
        true
    }
    Scaffold(
        modifier = keyboard,
        topBar = { RepositoryTopBar("Filters", "Back to the list", onBack, state.notice, sources::dismissNotice) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.filterWidth()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(
                        onClick = {
                            choosing = null
                            sources.choose(emptyList())
                        },
                        enabled = browsing.filters.isNotEmpty(),
                    ) { Text("Reset") }
                    if (selection.canSave && missing.isEmpty()) {
                        IconButton(onClick = onSave) { Icon(SaveSearch, contentDescription = "Save this search…") }
                    }
                    Button(onClick = onSearch, enabled = missing.isEmpty()) { Text("Search with these") }
                }
                HorizontalDivider()
            }
            LazyColumn(
                modifier = Modifier.filterWidth(),
                contentPadding = PaddingValues(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (browsing.saved.isNotEmpty()) {
                    item(key = "saved") {
                        Column {
                            SavedSearches(browsing.saved, selection, sources, onSearch = onSavedSearch)
                        }
                    }
                }
                if (offered == null) {
                    item(key = "loading") { Column { browsing.offersProblem?.let { FiltersProblem(it, sources) } ?: Asking() } }
                }
                if (missing.isNotEmpty()) {
                    item(key = "missing") {
                        Text(
                            "The source no longer offers: ${missing.joinToString { it.path.last().label }}. Reset the filters to search again.",
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                item(key = "limits") {
                    Explanation("Filters the extension loads from your server, such as its libraries or genres, may be missing. Renkan gives extensions no place to keep them.")
                }
                items(visible, key = { it.key }) { line ->
                    val row = line.row
                    val value = current[row.path] ?: row.initial
                    if (line.option != null) {
                        OptionRow(line.option, row.depth + 1, value == line.option.value) {
                            choosing = null
                            choose(row, line.option.value)
                        }
                    } else {
                        val group = row.filter is SourceFilter.Group
                        val expanded = if (group) row.path !in collapsed else row.path == choosing
                        Filter(row, value, expanded, onToggle = {
                            if (group) collapsed = if (expanded) collapsed + setOf(row.path) else collapsed - setOf(row.path)
                            choosing = if (group || expanded) null else row.path
                        }) { choose(row, it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionRow(option: Option, depth: Int, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.filterPlace(depth).selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Text(option.label, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun Modifier.filterWidth() = widthIn(max = 460.dp).fillMaxWidth()
private fun Modifier.filterPlace(depth: Int) = fillMaxWidth().padding(start = 16.dp * depth.coerceAtMost(3))

@Composable
private fun Filter(row: PlacedFilter, value: FilterValue?, expanded: Boolean, onToggle: () -> Unit, onChange: (FilterValue) -> Unit) {
    val place = Modifier.filterPlace(row.depth)
    when (val filter = row.filter) {
        is SourceFilter.Heading -> if (filter.name.isBlank()) HorizontalDivider(place) else {
            Text(filter.name, place.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        }
        is SourceFilter.Toggle -> {
            val on = (value as? FilterValue.Toggle)?.on ?: filter.on
            Row(
                place.toggleable(on, role = Role.Checkbox) { onChange(FilterValue.Toggle(it)) }.heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(on, onCheckedChange = null)
                Text(row.name, style = MaterialTheme.typography.bodyLarge)
            }
        }
        is SourceFilter.Text -> OutlinedTextField(
            value = (value as? FilterValue.Text)?.text ?: filter.text,
            onValueChange = { onChange(FilterValue.Text(it.take(MAX_TYPED))) },
            modifier = place,
            label = { Text(row.name) },
            singleLine = true,
        )
        is SourceFilter.Group, is SourceFilter.Sort, is SourceFilter.Select, is SourceFilter.Include -> {
            val group = filter is SourceFilter.Group
            val background = if (group) Modifier.background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.small) else Modifier
            Row(
                place.then(background).clickable(
                    role = Role.Button,
                    onClickLabel = if (expanded) "Collapse" else "Expand",
                    onClick = onToggle,
                ).semantics {
                    if (group || filter is SourceFilter.Sort) heading()
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }.heightIn(min = 48.dp).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(row.name, style = if (group) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge)
                    if (!group) {
                        val selected = row.options.firstOrNull { it.value == value }
                        val summary = selected?.label ?: when (value) {
                            is FilterValue.Option -> "${value.option.label} (no longer offered)"
                            is FilterValue.Sort -> "${value.option.label} (no longer offered)"
                            else -> "Not set"
                        }
                        Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Icon(Disclosure, contentDescription = null, modifier = Modifier.rotate(if (expanded) 180f else 0f))
            }
        }
    }
}

private val Rules = listOf(
    Option("ignore", FilterValue.Include(IncludeRule.Ignore), "Doesn't matter"),
    Option("include", FilterValue.Include(IncludeRule.Include), "Include"),
    Option("exclude", FilterValue.Include(IncludeRule.Exclude), "Exclude"),
)
private val SaveSearch = ImageVector.Builder("Save search", 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes("M5 3H19V22L12 17L5 22ZM11 6V9H8V11H11V14H13V11H16V9H13V6Z"), fill = SolidColor(Color.Black)).build()
private val Disclosure = ImageVector.Builder("Disclosure", 24.dp, 24.dp, 24f, 24f)
    .addPath(pathData = addPathNodes("M5 9L7 7L12 12L17 7L19 9L12 16Z"), fill = SolidColor(Color.Black)).build()
private const val MAX_TYPED = 500
