package app.renkan.library

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * What a person agreed to when they asked for something, which ends once what they were looking at
 * changes: another window, another listing, another revealed category, or the library closing.
 *
 * An action that waits after it was accepted reads [active] again when it runs, and refuses once the
 * agreement ended, so what the person saw no longer makes the action stand. Ending it is final:
 * nothing brings the same agreement back, and showing the same thing again begins another one.
 */
class Agreement {
    private val ended = MutableStateFlow(false)

    /** Whether the agreement still stands. False once [end] was called, on whichever thread asks. */
    val active: Boolean get() = !ended.value

    /** Ends the agreement. Calling it again changes nothing. */
    fun end() {
        ended.value = true
    }
}
