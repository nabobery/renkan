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
 * Shows the dialog [create] makes, all on the thread of the interface, and gives back what the dialog holds
 * however it ends. Cancelling closes an open one and does not wait for it.
 */
suspend fun pickWith(create: () -> FileNameDialog): PickedPath? = suspendCancellableCoroutine { waiting ->
    EventQueue.invokeLater {
        if (!waiting.isActive) return@invokeLater
        waiting.resumeWith(
            runCatching {
                val dialog = create()
                waiting.invokeOnCancellation { EventQueue.invokeLater(dialog::dispose) }
                try {
                    dialog.show()
                    PickedPath.of(dialog.folder, dialog.name)
                } finally {
                    dialog.dispose()
                }
            },
        )
    }
}
