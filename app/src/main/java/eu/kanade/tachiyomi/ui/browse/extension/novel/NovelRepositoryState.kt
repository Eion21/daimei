package eu.kanade.tachiyomi.ui.browse.extension.novel

import android.content.Context
import android.util.AtomicFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalog
import eu.kanade.tachiyomi.extension.novel.NovelExtensionCatalogEntry
import eu.kanade.tachiyomi.extension.novel.NovelExtensionRepositories
import eu.kanade.tachiyomi.extension.novel.NovelExtensionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException

@Inject
@SingleIn(AppScope::class)
internal class NovelRepositoryState(context: Context) {
    private val repositories by lazy {
        NovelExtensionRepositories(RepositoryStorage(File(context.filesDir, "novel-repositories.json")))
    }
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(Snapshot())
    val state = mutableState.asStateFlow()

    data class Snapshot(
        val configured: List<NovelExtensionRepository> = emptyList(),
        val catalog: NovelExtensionCatalog? = null,
    )

    fun contains(row: NovelExtensionCatalogEntry): Boolean = mutableState.value.catalog?.entries?.contains(row) == true

    suspend fun refresh(force: Boolean = false) = transact {
        if (force || mutableState.value.catalog == null) {
            mutableState.value = Snapshot(repositories.snapshot(), repositories.refreshCatalog())
        }
    }

    suspend fun add(url: String): NovelExtensionRepositories.AddResult = transact {
        repositories.addExternalRepository(url.trim(), explicitConsent = true).also { result ->
            if (result is NovelExtensionRepositories.AddResult.Added) {
                val current = mutableState.value.catalog
                mutableState.value = Snapshot(
                    repositories.snapshot(),
                    current?.copy(entries = current.entries + result.entries),
                )
            }
        }
    }

    suspend fun remove(repository: NovelExtensionRepository) = transact {
        if (repositories.removeExternalRepository(repository.url)) {
            val current = mutableState.value.catalog
            mutableState.value = Snapshot(
                repositories.snapshot(),
                current?.copy(
                    entries = current.entries.filterNot { it.repository == repository },
                    failedRepositories = current.failedRepositories - repository,
                ),
            )
        }
    }

    private suspend fun <T> transact(action: () -> T): T = withContext(Dispatchers.IO) {
        operations.withLock { action() }
    }
}

private class RepositoryStorage(path: File) : NovelExtensionRepositories.Storage {
    private val file = AtomicFile(path)

    override fun loadExternalRepositoryUrls(): List<String> = try {
        Json.decodeFromString(file.readFully().decodeToString())
    } catch (_: FileNotFoundException) {
        emptyList()
    }

    override fun saveExternalRepositoryUrls(urls: List<String>) {
        val bytes = Json.encodeToString(urls).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}
