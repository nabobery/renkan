package app.renkan.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.fillableData
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import app.renkan.backup.CopyFileProblem
import app.renkan.backup.RecoverySecretText
import app.renkan.backup.RecoveryState

internal const val RECOVERY_SECRET_TAG = "recovery-secret"
internal const val NO_SECRET_STORE = "This device has no secret store Renkan can use, so copies can't be encrypted here."
internal const val ENCRYPTED_COPY_LIMIT = "Encrypted copies hold up to 64 MiB of copy data, and copies without encryption up to 256 MiB."
internal const val ENCRYPTED_COPY_NOTE =
    "Renkan makes a recovery secret, keeps it in this device's secret store and shows it to you once. You need it to " +
        "recover the copies on another device or after reinstalling."

/** The choice to encrypt copies, or why it isn't offered. Encryption starts off. */
@Composable
internal fun EncryptionChoice(available: Boolean, encrypted: Boolean, onChange: (Boolean) -> Unit) {
    if (!available) {
        Line(NO_SECRET_STORE)
    } else {
        Choice("Encrypt copies", encrypted, onChange = onChange)
        Explanation(ENCRYPTED_COPY_LIMIT)
        if (encrypted) Explanation(ENCRYPTED_COPY_NOTE)
    }
}

/** The recovery secret of a new encrypted schedule, shown until the person says they saved it. */
@Composable
internal fun RecoverySecretShown(secret: RecoverySecretText, onSaved: () -> Unit) {
    BackupSection("Save your recovery secret") {
        Line(
            "You need this secret to recover these copies on another device or after reinstalling Renkan. Keep it " +
                "somewhere safe, such as a password manager. Renkan can't show it again.",
        )
        SelectionContainer {
            Text(secret.text, Modifier.repositoryContent().testTag(RECOVERY_SECRET_TAG), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
        }
        Button(onClick = onSaved, modifier = Modifier.repositoryContent()) { Text("I've saved it") }
    }
}

/**
 * Asks for the recovery secret when the folder holds encrypted copies that weren't opened. The caller keeps [typed], so
 * that it stays while the copies are checked again.
 */
@Composable
internal fun UnlockCopies(found: RecoveryState.Found, typed: String, onType: (String) -> Unit, onUnlock: (String) -> Unit) {
    if ((found.unusable[CopyFileProblem.Locked] ?: 0) == 0) return
    if (found.wrongSecret) {
        Text(
            "That recovery secret doesn't open the encrypted copies in this folder. Check it and try again.",
            Modifier.repositoryContent().semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(
            value = typed,
            onValueChange = { onType(it.take(MOST_TYPED)) },
            modifier = Modifier.repositoryContent().semantics {
                inputText = AnnotatedString("")
                FillableData.createFromText("")?.let { fillableData = it }
            },
            label = { Text("Recovery secret") },
            supportingText = { Text("Type or paste the secret you saved when you set up the schedule.") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        )
    }
    OutlinedButton(onClick = { onUnlock(typed) }, enabled = typed.isNotBlank(), modifier = Modifier.repositoryContent()) {
        Text("Open encrypted copies")
    }
}

private const val MOST_TYPED = 200
