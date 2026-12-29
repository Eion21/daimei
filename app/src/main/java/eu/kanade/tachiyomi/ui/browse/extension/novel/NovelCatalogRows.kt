package eu.kanade.tachiyomi.ui.browse.extension.novel

import androidx.compose.foundation.layout.Column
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
import eu.kanade.tachiyomi.extension.novel.NovelInstallPhase
import eu.kanade.tachiyomi.extension.novel.NovelInstalledRead
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

internal fun LazyListScope.novelCatalogRows(
    catalog: NovelExtensionCatalog?,
    work: NovelCatalogViewModel.Work,
    searchQuery: String?,
    install: NovelDistributionUiState,
    installedFacts: Map<String, NovelInstalledRead>,
    canInstall: (NovelExtensionCatalogEntry) -> Boolean,
    onInstall: (NovelExtensionCatalogEntry) -> Unit,
    onReviewExecution: (String) -> Unit,
    externalApprovals: Set<NovelExtensionCatalogEntry>,
    onRevokeInstallation: (NovelExtensionCatalogEntry) -> Unit,
    noRepositories: Boolean,
    onAddRepository: () -> Unit,
) {
    if (work.busy) item(key = "novel-catalog-progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    if (noRepositories && !work.busy) item(key = "novel-catalog-empty") {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(MR.strings.novel_repository_none))
            Text(
                stringResource(MR.strings.novel_repository_disclaimer),
                Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onAddRepository) { Text(stringResource(MR.strings.novel_repository_add)) }
        }
    }
    val error = work.error ?: MR.strings.novel_repositories_refresh_error.takeIf {
        catalog?.failedRepositories?.isNotEmpty() == true
    }
    if (error != null) item(key = "novel-catalog-error") {
        Text(stringResource(error), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
    }
    val terms = searchQuery.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)
    val groups = catalog?.entries.orEmpty()
        .filter { row ->
            terms.isEmpty() || terms.any {
                row.displayName().contains(it, ignoreCase = true) || row.entry.packageName.contains(it, ignoreCase = true)
            }
        }
        .distinctBy { it.repository.url to it.entry.packageName }
        .groupBy { row -> catalogRowState(row.entry, installedFacts[row.entry.packageName]) }
    val sections = listOf(
        MR.strings.ext_updates_pending to groups[NovelCatalogRowState.UPDATE].orEmpty(),
        MR.strings.ext_installed to groups[NovelCatalogRowState.INSTALLED].orEmpty(),
        MR.strings.novel_extensions_available to run {
            val available = groups[NovelCatalogRowState.AVAILABLE].orEmpty()
            val blocked = groups[NovelCatalogRowState.BLOCKED].orEmpty()
            (available + blocked).sortedBy { row -> row.displayName().lowercase() }
        },
    )
    val busy = install.busy || install.externalPrompt != null || install.phase in pendingPhases
    sections.forEachIndexed { index, (title, rows) ->
        if (rows.isEmpty()) return@forEachIndexed
        item(key = "novel-section-$index") {
            Text(
                stringResource(title),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        items(rows, key = { "novel:${it.repository.url}:${it.entry.packageName}" }) { row ->
            val status = catalogRowState(row.entry, installedFacts[row.entry.packageName])
            val eligible = canInstall(row)
            val expectedOrigin = row.repository.url.takeUnless { row.repository.official }
            val isTarget = install.catalogTarget == row.entry.packageName && install.catalogTargetRepository == expectedOrigin
            val fraction = install.downloadFraction.takeIf { isTarget }
            val installing = isTarget && fraction == null && (install.busy || install.phase in activeInstallPhases) &&
                (status != NovelCatalogRowState.INSTALLED || install.phase in activeInstallPhases)
            val failed = isTarget && install.error != null && install.phase != NovelInstallPhase.CANCELLED
            val operation = install.operationId?.takeIf {
                eligible && (row.repository.official || isTarget) && install.operationPackage == row.entry.packageName &&
                    install.operationVersion == (installedFacts[row.entry.packageName] as? NovelInstalledRead.Present)
                        ?.facts?.longVersionCode && install.phase in installedPhases
            }
            ListItem(
                headlineContent = { Text(row.displayName()) },
                supportingContent = {
                    val origin = if (row.repository.official) {
                        stringResource(MR.strings.novel_repository_official)
                    } else {
                        row.repository.url.toHttpUrl().host
                    }
                    Column {
                        Text("$origin · ${row.entry.versionName}")
                        if (status == NovelCatalogRowState.INSTALLED && operation != null &&
                            install.execution != NovelDistributionExecutionConsent.Result.RECOGNIZED
                        ) {
                            Text(stringResource(MR.strings.novel_install_installed))
                        }
                        when {
                            fraction != null -> LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                            installing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            failed -> Text(
                                stringResource(
                                    when (install.error) {
                                        "EXTERNAL_IDENTITY" -> MR.strings.novel_external_identity_error
                                        "EXTERNAL_REVOKE_FAILED" -> MR.strings.novel_external_revoke_error
                                        else -> MR.strings.novel_install_failed
                                    },
                                ),
                                color = MaterialTheme.colorScheme.error,
                            )
                            status == NovelCatalogRowState.BLOCKED && row.entry.packageName in installedFacts -> {
                                Text(stringResource(MR.strings.novel_install_identity_unavailable))
                            }
                        }
                        if (row in externalApprovals) {
                            TextButton(onClick = { onRevokeInstallation(row) }, enabled = !busy) {
                                Text(stringResource(MR.strings.novel_external_revoke))
                            }
                        }
                    }
                },
                trailingContent = {
                    when {
                        fraction != null -> Text(stringResource(MR.strings.ext_downloading))
                        installing -> Text(stringResource(MR.strings.ext_installing))
                        operation != null && status == NovelCatalogRowState.INSTALLED &&
                            install.execution != NovelDistributionExecutionConsent.Result.RECOGNIZED -> {
                            TextButton(onClick = { onReviewExecution(operation) }, enabled = !busy) {
                                Text(stringResource(MR.strings.novel_install_sources_title))
                            }
                        }
                        status == NovelCatalogRowState.INSTALLED -> Text(stringResource(MR.strings.novel_install_installed))
                        eligible && status in setOf(NovelCatalogRowState.AVAILABLE, NovelCatalogRowState.UPDATE) -> {
                            val label = when {
                                failed -> MR.strings.action_retry
                                status == NovelCatalogRowState.UPDATE -> MR.strings.ext_update
                                else -> MR.strings.ext_install
                            }
                            TextButton(onClick = { onInstall(row) }, enabled = !busy) { Text(stringResource(label)) }
                        }
                    }
                },
            )
        }
    }
}

private val activeInstallPhases = setOf(
    NovelInstallPhase.PREPARING, NovelInstallPhase.PERMISSION_REQUIRED, NovelInstallPhase.STAGED,
    NovelInstallPhase.COMMITTING, NovelInstallPhase.PENDING_USER_ACTION,
)
private val pendingPhases = activeInstallPhases + NovelInstallPhase.RECOVERY_REQUIRED
private val installedPhases = setOf(NovelInstallPhase.INSTALLED_HELD, NovelInstallPhase.INSTALLED_UNRECOGNIZED)

// The app names no site: the label comes from the package the user's catalog lists.
private fun NovelExtensionCatalogEntry.displayName(): String =
    entry.packageName.substringAfterLast('.').replaceFirstChar { it.titlecase() }
