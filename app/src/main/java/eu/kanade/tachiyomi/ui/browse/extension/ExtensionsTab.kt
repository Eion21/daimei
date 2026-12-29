// Modified for Daimei; see MODIFICATIONS.md.
package eu.kanade.tachiyomi.ui.browse.extension

import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.browse.ExtensionScreen
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelCatalogScreen
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelCatalogViewModel
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelCatalogInstallEffects
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelDistributionScreen
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelDistributionViewModel
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelExecutionDialog
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelExternalSignerDialog
import eu.kanade.tachiyomi.ui.browse.extension.novel.NovelExternalRevokeDialog
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalogEntry
import eu.kanade.tachiyomi.ui.browse.extension.novel.novelCatalogRows
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.novel.NovelInstalledRead
import eu.kanade.tachiyomi.ui.browse.extension.details.ExtensionDetailsScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.util.system.isPackageInstalled
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun extensionsTab(
    extensionsViewModel: ExtensionsViewModel,
): TabContent {
    val navigator = LocalNavigator.currentOrThrow
    val context = LocalContext.current
    val catalogViewModel = metroViewModel<NovelCatalogViewModel>()
    val installViewModel = metroViewModel<NovelDistributionViewModel>()

    val updatesCount by extensionsViewModel.updatesCount.collectAsStateWithLifecycle()
    var privateExtensionToUninstall by remember { mutableStateOf<Extension.Installed?>(null) }

    return TabContent(
        titleRes = MR.strings.label_extensions,
        badgeNumber = updatesCount.takeIf { it > 0 },
        searchEnabled = true,
        actions = extensionRepositoryOverflowActions(
            filterLabel = stringResource(MR.strings.action_filter),
            repositoryLabel = stringResource(MR.strings.novel_catalog_title),
            openFilter = { navigator.push(ExtensionFilterScreen()) },
            navigate = { navigator.push(it) },
        ) + if (installViewModel.experimental) {
            listOf(AppBar.OverflowAction(stringResource(MR.strings.s39_title), { navigator.push(NovelDistributionScreen()) }))
        } else {
            emptyList()
        },
        content = { contentPadding, _ ->
            val state by extensionsViewModel.state.collectAsStateWithLifecycle()
            val catalog by catalogViewModel.state.collectAsStateWithLifecycle()
            val catalogWork by catalogViewModel.work.collectAsStateWithLifecycle()
            val install by installViewModel.state.collectAsStateWithLifecycle()
            var resumeCount by remember { mutableStateOf(0) }
            LifecycleResumeEffect(Unit) {
                resumeCount++
                onPauseOrDispose { }
            }
            val packages = remember(catalog.catalog) {
                catalog.catalog?.entries.orEmpty().map { it.entry.packageName }.toSet()
            }
            val installedFacts by produceState<Map<String, NovelInstalledRead>>(
                emptyMap(), packages, listOf(install.phase, install.installed, resumeCount),
            ) {
                value = installViewModel.observeCatalogPackages(packages)
            }
            val catalogRows = catalog.catalog?.entries.orEmpty()
            val externalApprovals by produceState(emptySet(), catalogRows, install.trustRevision) {
                value = installViewModel.observeExternalApprovals(catalogRows)
            }
            var revokeRow by remember { mutableStateOf<NovelExtensionCatalogEntry?>(null) }
            revokeRow?.let { row ->
                NovelExternalRevokeDialog(
                    row = row,
                    onConfirm = { installViewModel.revokeExternalInstallation(row); revokeRow = null },
                    onClose = { revokeRow = null },
                )
            }
            var executionOperation by remember { mutableStateOf<String?>(null) }
            NovelCatalogInstallEffects(installViewModel, install)
            install.externalPrompt?.let { row ->
                NovelExternalSignerDialog(row) { approved -> installViewModel.answerExternalSigner(row, approved) }
            }
            executionOperation?.let { operation ->
                NovelExecutionDialog(
                    onAccept = { installViewModel.authorizeExecution(operation, explicitConsent = true) },
                    onClose = { executionOperation = null },
                )
            }

            BackHandler(enabled = state.searchQuery != null) {
                extensionsViewModel.search(null)
            }

            ExtensionScreen(
                state = state,
                contentPadding = contentPadding,
                searchQuery = state.searchQuery,
                onLongClickItem = { extension ->
                    when (extension) {
                        is Extension.Available -> extensionsViewModel.installExtension(extension)
                        is Extension.Installed -> {
                            if (context.isPackageInstalled(extension.pkgName)) {
                                extensionsViewModel.uninstallExtension(extension)
                            } else {
                                privateExtensionToUninstall = extension
                            }
                        }
                    }
                },
                onClickItemCancel = extensionsViewModel::cancelInstallUpdateExtension,
                onClickUpdateAll = extensionsViewModel::updateAllExtensions,
                onOpenWebView = { extension ->
                    extension.sources.getOrNull(0)?.let {
                        navigator.push(
                            WebViewScreen(
                                url = it.baseUrl,
                                initialTitle = it.name,
                                sourceId = it.id,
                            ),
                        )
                    }
                },
                onInstallExtension = extensionsViewModel::installExtension,
                onOpenExtension = { navigator.push(ExtensionDetailsScreen(it.pkgName)) },
                onTrustExtension = { extensionsViewModel.trustExtension(it) },
                onUninstallExtension = { extensionsViewModel.uninstallExtension(it) },
                onUpdateExtension = extensionsViewModel::updateExtension,
                onRefresh = {
                    catalogViewModel.refresh()
                    extensionsViewModel.findAvailableExtensions()
                },
                catalogVisible = true,
                catalog = {
                    novelCatalogRows(
                        catalog.catalog,
                        catalogWork,
                        state.searchQuery,
                        install,
                        installedFacts,
                        installViewModel::canInstallCatalogRow,
                        installViewModel::installCatalogRow,
                        onReviewExecution = { executionOperation = it },
                        externalApprovals = externalApprovals,
                        onRevokeInstallation = { revokeRow = it },
                        noRepositories = catalog.catalog != null && catalog.configured.isEmpty(),
                        onAddRepository = { navigator.push(NovelCatalogScreen()) },
                    )
                },
            )

            privateExtensionToUninstall?.let { extension ->
                ExtensionUninstallConfirmation(
                    extensionName = extension.name,
                    onClickConfirm = {
                        extensionsViewModel.uninstallExtension(extension)
                    },
                    onDismissRequest = {
                        privateExtensionToUninstall = null
                    },
                )
            }
        },
    )
}

@Composable
private fun ExtensionUninstallConfirmation(
    extensionName: String,
    onClickConfirm: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        title = {
            Text(text = stringResource(MR.strings.ext_confirm_remove))
        },
        text = {
            Text(text = stringResource(MR.strings.remove_private_extension_message, extensionName))
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onClickConfirm()
                    onDismissRequest()
                },
            ) {
                Text(text = stringResource(MR.strings.ext_remove))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        onDismissRequest = onDismissRequest,
    )
}
