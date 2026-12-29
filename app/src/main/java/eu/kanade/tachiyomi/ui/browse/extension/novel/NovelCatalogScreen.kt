package eu.kanade.tachiyomi.ui.browse.extension.novel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class NovelCatalogScreen : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = metroViewModel<NovelCatalogViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()
        val work by viewModel.work.collectAsStateWithLifecycle()
        var adding by rememberSaveable { mutableStateOf(false) }
        var url by rememberSaveable { mutableStateOf("") }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.novel_catalog_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(contentPadding = padding) {
                if (work.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                items(state.configured, key = { it.url }) { repository ->
                    ListItem(
                        headlineContent = {
                            Text(if (repository.official) stringResource(MR.strings.novel_repository_official) else repository.url)
                        },
                        supportingContent = if (repository.official) {
                            { Text(repository.url) }
                        } else {
                            null
                        },
                        trailingContent = {
                            TextButton(onClick = { viewModel.remove(repository) }, enabled = !work.busy) {
                                Text(stringResource(MR.strings.ext_remove))
                            }
                        },
                    )
                }
                item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.configured.isEmpty()) {
                            Text(stringResource(MR.strings.novel_repository_none))
                        }
                        Text(
                            stringResource(MR.strings.novel_repository_disclaimer),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = { adding = true }, enabled = !work.busy) {
                            Text(stringResource(MR.strings.novel_repository_add))
                        }
                        if (!adding) work.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
        if (adding) {
            AlertDialog(
                onDismissRequest = { if (!work.busy) adding = false },
                title = { Text(stringResource(MR.strings.novel_repository_add)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(MR.strings.novel_repository_disclaimer))
                        OutlinedTextField(
                            value = url,
                            onValueChange = { if (it.length <= 2048) url = it },
                            label = { Text(stringResource(MR.strings.novel_catalog_url)) },
                            supportingText = { work.error?.let { Text(stringResource(it)) } },
                            isError = work.error != null,
                            singleLine = true,
                            enabled = !work.busy,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.add(url) { url = ""; adding = false } },
                        enabled = url.isNotBlank() && !work.busy,
                    ) { Text(stringResource(MR.strings.action_save)) }
                },
                dismissButton = {
                    TextButton(onClick = { adding = false }, enabled = !work.busy) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}
