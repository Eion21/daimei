package eu.kanade.tachiyomi.ui.reader.novel

import eu.kanade.tachiyomi.source.novel.NovelSourceAdapter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The page a novel chapter was listed with, when it is one a browser view may open.
 *
 * It is the URL the source wrote into the chapter memo, the same one the source fetches. Only an absolute `http` or
 * `https` URL qualifies: anything else (`javascript:`, `intent:`, `file:`, `content:`, a relative path) is null, so
 * a source can never use the reader's error state to open something that is not a web page.
 */
internal fun novelChapterWebUrl(memo: JsonObject): String? {
    val raw = (memo[NovelSourceAdapter.KEY_URL] as? JsonPrimitive)?.contentOrNull ?: return null
    return webPageUrlOrNull(raw)
}

internal fun webPageUrlOrNull(raw: String): String? {
    val url = raw.trim().toHttpUrlOrNull() ?: return null
    return url.takeIf { it.scheme == "http" || it.scheme == "https" }?.toString()
}
