package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Groups restored entries into batches of at most [maxEntries], closing a batch early once the novel text it holds
 * reaches [maxTextChars].
 *
 * Upstream restores 100 entries per batch, which is cheap for manga metadata. A Daimei entry also carries the text of
 * its downloaded chapters, and a hundred novels of it at once, plus the decoded copy `restoreNovelState` makes, is
 * the memory spike streaming the backup was meant to remove. An entry heavier than the limit still gets a batch of
 * its own: it is read whole either way.
 */
internal fun Flow<BackupManga>.chunkedForRestore(
    maxEntries: Int = MAX_ENTRIES_PER_BATCH,
    maxTextChars: Long = MAX_TEXT_CHARS_PER_BATCH,
): Flow<List<BackupManga>> {
    require(maxEntries > 0 && maxTextChars > 0)
    return flow {
        var batch = ArrayList<BackupManga>(maxEntries)
        var batchChars = 0L
        collect { entry ->
            val entryChars = entry.novelContents.sumOf { it.content.length.toLong() }
            if (batch.isNotEmpty() && batchChars + entryChars > maxTextChars) {
                emit(batch)
                batch = ArrayList(maxEntries)
                batchChars = 0L
            }
            batch += entry
            batchChars += entryChars
            if (batch.size >= maxEntries) {
                emit(batch)
                batch = ArrayList(maxEntries)
                batchChars = 0L
            }
        }
        if (batch.isNotEmpty()) emit(batch)
    }
}

private const val MAX_ENTRIES_PER_BATCH = 100

/** About 8 MiB of heap: the JSON text is held as UTF-16. */
private const val MAX_TEXT_CHARS_PER_BATCH = 4L * 1024 * 1024
