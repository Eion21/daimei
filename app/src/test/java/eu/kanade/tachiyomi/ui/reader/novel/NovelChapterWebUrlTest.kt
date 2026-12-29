package eu.kanade.tachiyomi.ui.reader.novel

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NovelChapterWebUrlTest {

    private fun memo(url: String?) = JsonObject(url?.let { mapOf("novelChapterUrl" to JsonPrimitive(it)) }.orEmpty())

    @Test
    fun `an absolute http or https page is offered`() {
        assertEquals("https://novels.invalid/n/1/c/2", novelChapterWebUrl(memo("https://novels.invalid/n/1/c/2")))
        assertEquals("http://novels.invalid/c?id=3", novelChapterWebUrl(memo("  http://novels.invalid/c?id=3 ")))
    }

    @Test
    fun `nothing that is not a web page is ever offered`() {
        for (url in listOf(
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///data/data/app/secret",
            "content://provider/x",
            "ftp://novels.invalid/c",
            "/relative/chapter",
            "",
        )) {
            assertNull(novelChapterWebUrl(memo(url)), url)
        }
        assertNull(novelChapterWebUrl(memo(null)))
    }
}
