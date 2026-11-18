package eu.kanade.tachiyomi.ui.browse.extension.novel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.tachiyomi.extension.novel.NovelExtensionRepositories.AddResult
import eu.kanade.tachiyomi.extension.novel.NovelExtensionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
internal class NovelCatalogViewModel(private val repositories: NovelRepositoryState) : ViewModel() {
    val state = repositories.state
    private val mutableWork = MutableStateFlow(Work())
    val work = mutableWork.asStateFlow()

    data class Work(val busy: Boolean = false, val error: StringResource? = null)

    init {
        refresh(force = false)
    }

    fun refresh(force: Boolean = true) = perform {
        repositories.refresh(force)
        null
    }

    fun add(url: String, onAdded: () -> Unit) = perform {
        when (repositories.add(url)) {
            is AddResult.Added -> {
                onAdded()
                null
            }
            AddResult.AlreadyConfigured -> MR.strings.novel_repository_duplicate
            AddResult.InvalidUrl, AddResult.Denied -> MR.strings.novel_catalog_error_url
            AddResult.FetchFailed -> MR.strings.novel_repository_fetch_error
        }
    }

    fun remove(repository: NovelExtensionRepository) = perform {
        repositories.remove(repository)
        null
    }

    private fun perform(operation: suspend () -> StringResource?) {
        if (mutableWork.value.busy) return
        mutableWork.value = Work(busy = true)
        viewModelScope.launch {
            val error = try {
                operation()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                MR.strings.novel_repository_storage_error
            }
            mutableWork.value = Work(error = error)
        }
    }
}
