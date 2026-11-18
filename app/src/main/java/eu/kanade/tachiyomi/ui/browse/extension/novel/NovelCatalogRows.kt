package eu.kanade.tachiyomi.ui.browse.extension.novel

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalog
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalogEntry
import eu.kanade.tachiyomi.extension.novel.NovelDistributionEntry
import eu.kanade.tachiyomi.extension.novel.NovelInstallPhase
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

internal fun LazyListScope.novelCatalogRows(
    catalog: NovelExtensionCatalog?,
    work: NovelCatalogViewModel.Work,
    searchQuery: String?,
    install: NovelDistributionUiState,
    canInstall: (NovelDistributionEntry) -> Boolean,
    onInstall: (NovelDistributionEntry) -> Unit,
    onReviewExecution: (String) -> Unit,
) {
    if (work.busy) item(key = "novel-catalog-progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    val error = work.error ?: MR.strings.novel_repositories_refresh_error.takeIf {
        catalog?.failedRepositories?.isNotEmpty() == true
    }
    if (error != null) item(key = "novel-catalog-error") {
        Text(stringResource(error), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
    }
    if (install.error != null && install.phase != NovelInstallPhase.CANCELLED) {
        item(key = "novel-install-error") {
            Text(stringResource(MR.strings.novel_install_failed), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        }
    }
    val terms = searchQuery.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
    val matches = catalog?.entries.orEmpty().filter { row ->
        terms.isEmpty() || terms.any { row.displayName().contains(it, ignoreCase = true) }
    }
    if (matches.isEmpty()) return
    item(key = "novel-catalog-available") {
        Text(
            stringResource(MR.strings.novel_extensions_available),
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.titleSmall,
        )
    }
    items(matches) { row ->
        val eligible = row.repository.official && canInstall(row.entry)
        val operation = install.operationId?.takeIf { install.operationPackage == row.entry.packageName && eligible }
        val installed = operation != null && install.operationVersion == row.entry.longVersionCode &&
            install.phase in setOf(NovelInstallPhase.INSTALLED_HELD, NovelInstallPhase.INSTALLED_UNRECOGNIZED)
        val busy = install.busy || install.phase in setOf(
            NovelInstallPhase.PREPARING, NovelInstallPhase.PERMISSION_REQUIRED, NovelInstallPhase.STAGED,
            NovelInstallPhase.COMMITTING, NovelInstallPhase.PENDING_USER_ACTION, NovelInstallPhase.RECOVERY_REQUIRED,
        )
        ListItem(
            headlineContent = { Text(row.displayName()) },
            supportingContent = {
                val origin = if (row.repository.official) {
                    stringResource(MR.strings.novel_repository_official)
                } else {
                    row.repository.url.toHttpUrl().host
                }
                val status = if (installed) " · ${stringResource(MR.strings.novel_install_installed)}" else ""
                Text("$origin · ${row.entry.versionName}$status")
            },
            trailingContent = {
                when {
                    installed && operation != null && install.execution != NovelDistributionExecutionConsent.Result.RECOGNIZED -> {
                        TextButton(onClick = { onReviewExecution(operation) }, enabled = !busy) {
                            Text(stringResource(MR.strings.novel_install_sources_title))
                        }
                    }
                    !installed && eligible -> {
                        TextButton(onClick = { onInstall(row.entry) }, enabled = !busy) {
                            Text(stringResource(MR.strings.ext_install))
                        }
                    }
                }
            },
        )
    }
}

private fun NovelExtensionCatalogEntry.displayName(): String {
    if (!repository.official) return entry.packageName
    return when (entry.packageName) {
        "app.novel.extension.matchanovels" -> "MatchaNovels"
        "app.novel.extension.skynovels" -> "SkyNovels"
        "app.novel.extension.jabrascan" -> "JabraScan"
        else -> entry.packageName
    }
}
