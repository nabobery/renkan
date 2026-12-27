package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.backup.BACKUP_GETS_OLD_AFTER_DAYS
import app.renkan.backup.BackupNotice

internal const val BACKUP_NOTICE_TAG = "backup-notice"

/** Says under the library's top bar that the last backup is getting old or the latest one failed, and opens Backups. */
@Composable
internal fun BackupNoticeBar(notice: BackupNotice, onOpen: () -> Unit, announce: Boolean = true) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                notice.text(),
                Modifier.testTag(BACKUP_NOTICE_TAG).semantics { if (announce) liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onOpen) { Text("Open Backups") }
        }
    }
}

internal fun BackupNotice.text() = when (this) {
    BackupNotice.Old -> "Your last backup is $BACKUP_GETS_OLD_AFTER_DAYS or more days old."
    BackupNotice.Failed -> "Your latest backup failed."
}
