// Based on Mihon (https://github.com/mihonapp/mihon, commit f0c8ccac1594433af68add8fd8ee0d02d2b1291e)
// app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt
// app/src/main/java/eu/kanade/presentation/browse/components/BaseSourceItem.kt
// Section headings from Komikku (https://github.com/komikku-app/komikku, commit 1cda457c90aa92fee885c73ecf4037641ca8e107)
// app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt
// Licensed under the Apache License, Version 2.0.
// Renkan uses the grouped rows for individual site choices and shows each origin in full.

package app.renkan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.renkan.library.storage.SiteOrigin
import app.renkan.source.ConfiguredSource
import app.renkan.source.SourceOffer
import app.renkan.source.Sources
import app.renkan.source.WebsiteAccess

/** Names [this] with its language, since an extension may offer one website in several. */
internal val SourceOffer.label: String
    get() {
        val title = name.ifBlank { sourceId.toString() }
        return if (sites == null) title else "$title (${language.ifBlank { "no language" }})"
    }

/** Asks which of the [suggested] sites the source may use. Only its own site, which comes first, is chosen beforehand. */
@Composable
internal fun WebsiteSetUpDialog(offer: SourceOffer, suggested: List<SiteOrigin>, onDismiss: () -> Unit, onConfirm: (Set<SiteOrigin>) -> Unit) {
    var chosen by remember(offer) { mutableStateOf(suggested.take(1).toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Set up ${offer.label}",
                    Modifier.semantics { heading() },
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge,
                )
                Text("The first site is selected by default. A site you allow can see what the extension asks it for. Renkan blocks requests to all other sites until you allow them.")
                SourceHeading("Sites listed by the repository")
                Column {
                    for (site in suggested) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(site in chosen, role = Role.Checkbox) { chosen = if (it) chosen + site else chosen - site }.heightIn(min = 48.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(site in chosen, onCheckedChange = null)
                            Text(site.address)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(chosen) }, enabled = chosen.isNotEmpty()) { Text("Set up") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Says which sites [website] asked for in vain, or returns null when there are none. */
internal fun refusedSites(website: WebsiteAccess): String? =
    website.asked.takeIf { it.isNotEmpty() }?.let { "It asked for ${counted(it.size, "site")} you haven't allowed." }

/** Opens the sites of [source], which can be allowed and removed there. */
@Composable
internal fun SitesButton(source: ConfiguredSource, sources: Sources) {
    val website = source.website ?: return
    var choosing by rememberSaveable(source.id) { mutableStateOf(false) }
    TextButton(onClick = { choosing = true }) { Text("Sites…") }
    if (choosing) SitesDialog(source, website, sources) { choosing = false }
}

@Composable
private fun SitesDialog(source: ConfiguredSource, website: WebsiteAccess, sources: Sources, onDone: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDone,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Sites ${source.name} may use",
                    Modifier.semantics { heading() },
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge,
                )
                if (website.asked.isNotEmpty()) {
                    SourceHeading("Asked for, not allowed")
                    Text("A site you allow can see what the extension asks it for. Allow only those you expect, such as one that keeps the pages' images.")
                    for (site in website.asked) SiteAction("Allow ${site.address}") { sources.approveSite(source.id, site) }
                }
                SourceHeading("Allowed")
                if (website.sites.isEmpty()) Text("None, so this source can't show anything.")
                for (site in website.sites) SiteAction("Remove ${site.address}") { sources.removeSite(source.id, site) }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}

@Composable
private fun SiteAction(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(label, Modifier.fillMaxWidth().padding(horizontal = 4.dp))
    }
}

/** Opens the website's own pages to sign in. Without an allowed site there is none to open. */
@Composable
internal fun WebsiteSignInButton(source: ConfiguredSource, sources: Sources) {
    val website = source.website ?: return
    if (website.sites.isNotEmpty()) TextButton(onClick = { sources.signIn(source.id) }) { Text(if (website.signedIn) "Sign in again…" else "Sign in…") }
}
