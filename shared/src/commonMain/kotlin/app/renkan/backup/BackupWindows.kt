package app.renkan.backup

import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * Lets several windows of one app use the same [backups], which hold one file at a time. The window that chose
 * last has it. The others show none and can't change or close it.
 */
class BackupWindows(private val backups: BackupPreviews) {

    private class Ownership(val window: BackupPreviews)

    private val owner = MutableStateFlow<Ownership?>(null)

    /**
     * The backups as one window uses them, for as long as [scope] lasts. [choose] chooses a file for [backups] with
     * that window's own picker. Close them when the window is gone for good.
     */
    fun open(scope: CoroutineScope, choose: () -> Unit): BackupPreviews = Window(scope, choose)

    internal inner class Window(scope: CoroutineScope, private val chooseFile: () -> Unit) : BackupPreviews {
        val instanceId = Uuid.random().toString()
        override val state: StateFlow<BackupState> =
            combine(owner, backups.state) { _, _ -> shown() }
                .stateIn(scope, SharingStarted.Eagerly, BackupState.Idle())

        private var chosen: PreviewWork? = null

        /** The flows emit apart, so both are read here. An owner that changed meanwhile emits again. */
        private fun shown(): BackupState {
            val before = owner.value
            val state = backups.state.value
            return if (before?.window === this && owner.value === before) state else BackupState.Idle()
        }

        /** No window has the backups until this choice has replaced what another one showed. */
        override fun choose() {
            if (owner.value?.window !== this) owner.value = null
            chooseFile()
            chosen = backups.current()
            owner.value = Ownership(this)
        }

        override fun readAs(app: AndroidBackupApp) = ifOwner { backups.readAs(app) }

        override fun select(result: Int, group: PreviewGroup, selected: Boolean) = ifOwner { backups.select(result, group, selected) }

        override fun showPage(index: Int) = ifOwner { backups.showPage(index) }

        override fun close() = ifOwner {
            owner.value = null
            backups.close()
        }

        /** What this window chose last, also when another window chose since. */
        override fun current(): PreviewWork {
            val held = owner.value?.takeIf { it.window === this }
            val work = chosen
            return PreviewWork {
                if (held != null) owner.compareAndSet(held, null)
                work?.end()
            }
        }

        private inline fun ifOwner(action: () -> Unit) {
            if (owner.value?.window === this) action()
        }
    }
}
