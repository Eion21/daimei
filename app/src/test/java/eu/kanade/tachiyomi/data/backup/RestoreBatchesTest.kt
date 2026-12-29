package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovelContent
import eu.kanade.tachiyomi.data.backup.restore.chunkedForRestore
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RestoreBatchesTest {

    private fun entry(url: String, textChars: Int = 0) = BackupManga(source = 1L, url = url).apply {
        if (textChars > 0) novelContents = listOf(BackupNovelContent(chapterUrl = "$url/c", content = "x".repeat(textChars)))
    }

    private suspend fun batches(entries: List<BackupManga>, maxEntries: Int = 100, maxTextChars: Long = 1_000) =
        entries.asFlow().chunkedForRestore(maxEntries, maxTextChars).toList().map { batch -> batch.map { it.url } }

    @Test
    fun `entries without text keep upstream's batches of a hundred`() = runTest {
        val sizes = batches(List(250) { entry("m$it") }).map { it.size }

        assertEquals(listOf(100, 100, 50), sizes)
    }

    @Test
    fun `a batch closes before the novel text it holds would pass the limit`() = runTest {
        val result = batches(List(5) { entry("n$it", textChars = 400) })

        assertEquals(listOf(listOf("n0", "n1"), listOf("n2", "n3"), listOf("n4")), result)
    }

    @Test
    fun `an entry heavier than the limit gets a batch of its own`() = runTest {
        val result = batches(listOf(entry("a", 1), entry("huge", 5_000), entry("b", 1)))

        assertEquals(listOf(listOf("a"), listOf("huge"), listOf("b")), result)
    }

    @Test
    fun `order and every entry survive batching`() = runTest {
        val entries = List(37) { entry("e$it", textChars = (it * 53) % 700) }

        val result = batches(entries, maxEntries = 7)

        assertEquals(entries.map { it.url }, result.flatten())
        result.forEach { assert(it.size <= 7) }
    }
}
