package app.renkan.backup

import java.awt.EventQueue
import kotlinx.coroutines.suspendCancellableCoroutine

/** A modal dialog that a person closes with the name of a file, or without one. */
interface FileNameDialog {
    val folder: String?
    val name: String?

    /** Returns once the dialog was closed. */
    fun show()
    fun dispose()
}

/**
 * Creates a picker that checks the choice on the AWT event thread before showing a dialog.
 * Cancelling closes an open dialog without waiting for it.
 */
fun desktopBackupPicker(create: () -> FileNameDialog) = RestorePicker { entry -> pickWith(entry, create) }

private suspend fun pickWith(entry: PickerEntry, create: () -> FileNameDialog): PickedPath? = suspendCancellableCoroutine { waiting ->
    EventQueue.invokeLater {
        if (!waiting.isActive) return@invokeLater
        waiting.resumeWith(
            runCatching {
                val dialog = create()
                waiting.invokeOnCancellation { EventQueue.invokeLater(dialog::dispose) }
                try {
                    if (!waiting.isActive || !entry.claim()) return@runCatching null
                    dialog.show()
                    PickedPath.of(dialog.folder, dialog.name)
                } finally {
                    dialog.dispose()
                }
            },
        )
    }
}
