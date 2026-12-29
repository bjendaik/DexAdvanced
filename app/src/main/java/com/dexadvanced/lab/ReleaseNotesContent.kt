package com.dexadvanced.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class ReleaseHistory(val installed: ReleaseNotes?, val entries: List<ReleaseNotes>)

@Composable
internal fun ReleaseNotesContent(notes: ReleaseNotes?, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (notes == null) {
            Text(stringResource(R.string.release_notes_missing), style = MaterialTheme.typography.bodySmall)
        } else {
            val locale = LocalConfiguration.current.locales[0]
            val text = notes.localized(locale)
            val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(notes.releaseDate)
            Text(date, style = MaterialTheme.typography.bodySmall)
            val sections = listOf(
                R.string.release_notes_features to text.features,
                R.string.release_notes_fixes to text.fixes,
                R.string.release_notes_improvements to text.improvements,
            )
            for ((heading, items) in sections) {
                if (items.isEmpty()) continue
                Text(stringResource(heading), style = MaterialTheme.typography.labelLarge)
                for (item in items) Text("• $item", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal data class ReleaseOfferNote(
    val version: String,
    val channelLabel: String?,
    val notes: ReleaseNotes?,
)

@Composable
internal fun ReleaseHistoryButton(
    scopeId: String,
    title: String,
    experimental: Boolean,
    installedVersion: String? = null,
    availableVersion: String? = null,
    availableNotes: ReleaseNotes? = null,
    extraOffers: List<ReleaseOfferNote> = emptyList(),
) {
    var open by rememberSaveable(scopeId) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }) {
        Text(stringResource(if (scopeId == ReleaseNotesStore.BASE) R.string.release_notes_history else R.string.release_notes_title))
    }
    if (!open) return
    val context = LocalContext.current
    val data by key(scopeId, installedVersion, availableVersion, experimental, extraOffers.size) {
        produceState<ReleaseHistory?>(null) {
            value = withContext(Dispatchers.IO) {
                val store = ReleaseNotesStore(context)
                val current = when {
                    scopeId == ReleaseNotesStore.BASE -> store.installedBase()
                    installedVersion != null -> store.installedModule(scopeId)
                    else -> null
                }
                ReleaseHistory(current?.takeIf { it.version == installedVersion }, store.history(scopeId, experimental))
            }
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val releases = data
                if (releases == null) {
                    Text(stringResource(R.string.release_notes_loading))
                } else {
                    if (installedVersion != null) {
                        Text(stringResource(R.string.release_notes_installed, installedVersion))
                        ReleaseNotesContent(releases.installed)
                    }
                    val shownVersions = LinkedHashSet<String>()
                    if (installedVersion != null) shownVersions.add(installedVersion)
                    if (extraOffers.isNotEmpty()) {
                        for (offer in extraOffers) {
                            if (offer.version.isBlank() || !shownVersions.add(offer.version)) continue
                            val heading = if (offer.channelLabel != null) {
                                stringResource(
                                    R.string.release_notes_offer,
                                    stringResource(R.string.release_notes_offer_channel, offer.version, offer.channelLabel),
                                )
                            } else {
                                stringResource(R.string.release_notes_offer, offer.version)
                            }
                            Text(heading, style = MaterialTheme.typography.labelLarge)
                            ReleaseNotesContent(offer.notes)
                        }
                    } else if (availableVersion != null && shownVersions.add(availableVersion)) {
                        Text(stringResource(R.string.release_notes_offer, availableVersion))
                        ReleaseNotesContent(availableNotes)
                    }
                    Text(stringResource(R.string.release_notes_history), style = MaterialTheme.typography.titleSmall)
                    val history = releases.entries.filter { it.version !in shownVersions }
                    if (history.isEmpty()) ReleaseNotesContent(null)
                    for (release in history) {
                        Text(release.version, style = MaterialTheme.typography.labelLarge)
                        ReleaseNotesContent(release)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.bug_close)) }
        },
    )
}
