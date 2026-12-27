package app.renkan.library

import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class LibraryPublication(val rows: LibraryState, val restoreLifetime: Any? = null)

/** The library and its restore-aware screens observe two views of the same atomic publication. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class LibraryPublications(initial: LibraryState) : StateFlow<LibraryState> {
    val instanceId = Uuid.random().toString()
    private val current = MutableStateFlow(LibraryPublication(initial))
    val publications = current.asStateFlow()

    override val value get() = current.value.rows
    override val replayCache get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<LibraryState>): Nothing {
        var last: LibraryState? = null
        current.collect { publication ->
            if (last != publication.rows) {
                last = publication.rows
                collector.emit(publication.rows)
            }
        }
    }

    fun update(change: (LibraryState) -> LibraryState) {
        current.update { it.copy(rows = change(it.rows)) }
    }

    fun compareAndSet(expected: LibraryState, next: LibraryState): Boolean {
        val previous = current.value
        return previous.rows === expected && current.compareAndSet(previous, previous.copy(rows = next))
    }

    fun startRestoreLifetime(change: (LibraryState) -> LibraryState) {
        val lifetime = Any()
        current.update { LibraryPublication(change(it.rows), lifetime) }
    }
}
