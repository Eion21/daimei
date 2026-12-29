package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovelContent
import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The novel fields Daimei adds to an entry (14, 15 and 114) through the streaming writer and reader. */
class NovelBackupStreamTest {

    private val parser = ProtoBuf

    @Test
    fun `a backup written by the old whole-backup encoder reads back entry by entry with its novel fields`() {
        val backup = Backup(backupManga = listOf(novelEntry("n1"), novelEntry("n2")))
        // What Daimei wrote before streaming: the whole Backup encoded at once.
        val oldBytes = parser.encodeToByteArray(Backup.serializer(), backup)

        val reader = BackupReader(Buffer().write(oldBytes), parser)
        val entries = buildList { while (reader.nextEntry()) add(reader.readEntry()) }

        assertEquals(listOf("n1", "n2"), entries.map { it.url })
        entries.forEach { entry ->
            assertEquals(0.375f, entry.chapters.single().lastBlockFraction)
            assertEquals(7L, entry.chapters.single().lastPageRead)
            assertEquals("fingerprint-${entry.url}", entry.chapters.single().contentFingerprint)
            assertEquals("{\"blocks\":[]}${entry.url}", entry.novelContents.single().content)
        }
    }

    @Test
    fun `the streaming writer produces the same bytes the old encoder did, so older builds can restore it`() {
        val backup = Backup(backupManga = listOf(novelEntry("n1"), novelEntry("n2")))

        val sink = Buffer()
        val writer = BackupWriter(sink, parser)
        backup.backupManga.forEach(writer::writeEntry)
        writer.writeMetadata(backup.copy(backupManga = emptyList()))

        assertArrayEquals(parser.encodeToByteArray(Backup.serializer(), backup), sink.readByteArray())
    }

    @Test
    fun `validation reads tracking and skips the novel text`() {
        val entry = novelEntry("n1").apply { tracking = listOf(BackupTracking(syncId = 2, libraryId = 3L)) }
        val bytes = parser.encodeToByteArray(Backup.serializer(), Backup(backupManga = listOf(entry)))

        val reader = BackupReader(Buffer().write(bytes), parser)
        val partial = buildList { while (reader.nextEntry()) add(reader.readEntry(TrackingOnly.serializer())) }

        assertEquals(listOf(2), partial.single().tracking.map { it.syncId })
    }

    @Serializable
    private class TrackingOnly(@ProtoNumber(18) val tracking: List<BackupTracking> = emptyList())

    private fun novelEntry(url: String) = BackupManga(
        source = 1L,
        url = url,
        title = "Novel $url",
        chapters = listOf(
            BackupChapter(url = "$url/c1", name = "Capítulo 1", lastPageRead = 7).apply {
                lastBlockFraction = 0.375f
                contentFingerprint = "fingerprint-$url"
            },
        ),
        novelContents = listOf(BackupNovelContent(chapterUrl = "$url/c1", content = "{\"blocks\":[]}$url")),
    )
}
