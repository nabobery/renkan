package app.renkan.backup

/** An inactive search. Only the backup validator can supply its exact, private text to storage. */
class ValidatedSearch private constructor(
    internal val sourceKey: String,
    internal val sourceWritten: Boolean,
    internal val name: String,
    internal val query: String?,
    internal val filters: String?,
) {
    override fun toString() = "ValidatedSearch"

    internal companion object {
        fun check(search: ImportedSearch, budget: RecordBudget): SearchDecision {
            val source = search.source.value as? ImportedSourceKey.Numbered ?: return SearchDecision.Unsupported
            if (search.hasUnknownFields || !search.source.isWritten && !source.isLocalFiles) return SearchDecision.Unsupported
            val query = search.query.value.takeIf { search.query.isWritten }
            val filters = search.filters.value.takeIf { search.filters.isWritten }
            budget.add(1 + (if (query != null) 1 else 0) + (if (filters != null) 1 else 0))
            if (!search.name.safeName() || query != null && !query.safeText(1024)) return SearchDecision.Unstorable
            if (!filters.isNullOrEmpty()) {
                if (!filters.safeText(16 * 1024)) return SearchDecision.Unstorable
                budget.addUse(filters)
                try {
                    validateFilterList(filters, budget)
                } catch (failure: BackupRejection) {
                    if (failure.problem !is BackupProblem.MalformedDocument) throw failure
                    return SearchDecision.Unsupported
                } catch (failure: TextLimitExceeded) {
                    return if (failure.isKey) SearchDecision.Unsupported else SearchDecision.Unstorable
                }
            }
            return SearchDecision.Accepted(ValidatedSearch(source.exactText, search.source.isWritten, search.name, query, filters))
        }
    }
}

internal sealed class SearchDecision(val omission: Omission?) {
    class Accepted(val facts: ValidatedSearch) : SearchDecision(null)
    object Unsupported : SearchDecision(Omission.Unsupported)
    object Unstorable : SearchDecision(Omission.Unstorable)
    object Repeated : SearchDecision(Omission.Repeated)
}

internal val searchTupleOrder = compareBy<ValidatedSearch> { it.sourceKey }.thenBy { it.sourceWritten }
    .thenBy { it.name }.thenBy { it.query }.thenBy { it.filters }

internal fun validateSavedSearches(snapshot: ImportSnapshot, limits: BackupLimits, ensureActive: () -> Unit) =
    validateSavedSearches(snapshot, RecordBudget(limits.maxRecords, ensureActive))

internal fun validateSavedSearches(snapshot: ImportSnapshot, budget: RecordBudget): List<SearchDecision> {
    val ensureActive = budget.ensureActive
    val searches = snapshot.savedSearches
    if (searches.isEmpty()) return emptyList()
    if (snapshot.hasEarlyRecords || snapshot.app != AndroidBackupApp.Komikku) return List(searches.size) { SearchDecision.Unsupported }
    val decisions = searches.mapTo(ArrayList(searches.size)) {
        ensureActive()
        ValidatedSearch.check(it, budget)
    }
    val eligible = decisions.indices.filter { decisions[it] is SearchDecision.Accepted }
    fun facts(position: Int) = (decisions[position] as SearchDecision.Accepted).facts
    val sorted = eligible.sortedWith { a, b ->
        ensureActive()
        searchTupleOrder.compare(facts(a), facts(b))
    }
    var previous: ValidatedSearch? = null
    for (position in sorted) {
        ensureActive()
        val current = facts(position)
        if (previous != null && searchTupleOrder.compare(previous, current) == 0) decisions[position] = SearchDecision.Repeated
        previous = current
    }
    return decisions
}

internal fun String.safeName() = safeText(256) && isNotBlank()

private fun String.safeText(limit: Int): Boolean {
    if (length > limit) return false
    var bytes = 0
    var i = 0
    while (i < length) {
        val c = this[i++]
        bytes += when {
            c.isISOControl() || c.isLowSurrogate() -> return false
            c.isHighSurrogate() -> if (getOrNull(i++)?.isLowSurrogate() == true) 4 else return false
            c.code < 128 -> 1
            c.code < 2048 -> 2
            else -> 3
        }
        if (bytes > limit) return false
    }
    return true
}
