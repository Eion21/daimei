package eu.kanade.tachiyomi.ui.browse.extension.novel

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalogEntry
import eu.kanade.tachiyomi.extension.novel.NovelInstallPhase
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun NovelCatalogInstallEffects(
    viewModel: NovelDistributionViewModel,
    state: NovelDistributionUiState,
) {
    val context = LocalContext.current
    // In-memory only: a Settings result must not resume a request after process death.
    var awaitingPermission by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val operation = awaitingPermission
        awaitingPermission = null
        operation?.let(viewModel::onCatalogPermissionResult)
    }
    val operation = state.operationId ?: return
    if (!viewModel.isLiveCatalogOperation(operation)) return

    if (state.phase == NovelInstallPhase.PERMISSION_REQUIRED && awaitingPermission == null && !state.busy) {
        AlertDialog(
            onDismissRequest = { viewModel.cancelCatalogPermission(operation) },
            title = { Text(stringResource(MR.strings.novel_install_permission_title)) },
            text = { Text(stringResource(MR.strings.novel_install_permission_message)) },
            confirmButton = {
                TextButton(onClick = {
                    awaitingPermission = operation
                    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", context.packageName, null))
                    try {
                        permissionLauncher.launch(intent)
                    } catch (_: RuntimeException) {
                        awaitingPermission = null
                        viewModel.cancelCatalogPermission(operation)
                    }
                }) { Text(stringResource(MR.strings.action_settings)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelCatalogPermission(operation) }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
    if (state.phase == NovelInstallPhase.PENDING_USER_ACTION && !state.busy) {
        LifecycleResumeEffect(operation) {
            viewModel.presentCatalogConfirmation(operation)
            onPauseOrDispose { }
        }
    }
}

@Composable
internal fun NovelExecutionDialog(onAccept: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(MR.strings.novel_install_sources_title)) },
        text = { Text(stringResource(MR.strings.novel_install_sources_message)) },
        confirmButton = {
            TextButton(onClick = { onAccept(); onClose() }) {
                Text(stringResource(MR.strings.novel_install_sources_title))
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
internal fun NovelExternalSignerDialog(row: NovelExtensionCatalogEntry, onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text(stringResource(MR.strings.novel_external_trust_title)) },
        text = {
            Text(stringResource(MR.strings.novel_external_trust_message, row.entry.packageName, row.repository.url.toHttpUrl().host))
        },
        confirmButton = {
            TextButton(onClick = { onAnswer(true) }) { Text(stringResource(MR.strings.novel_external_trust_install)) }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(false) }) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}

@Composable
internal fun NovelExternalRevokeDialog(row: NovelExtensionCatalogEntry, onConfirm: () -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(MR.strings.novel_external_revoke)) },
        text = { Text(stringResource(MR.strings.novel_external_revoke_message, row.entry.packageName)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(MR.strings.novel_external_revoke_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
