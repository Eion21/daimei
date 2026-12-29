package eu.kanade.tachiyomi.data.coil

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.novel.NovelSourceAdapter
import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.app.di.HostNovelNetwork
import okhttp3.Call
import okhttp3.Headers

/** The client and headers a cover is fetched with, taken from the source the cover belongs to. */
class CoverRequestSource(val client: Call.Factory, val headers: Headers)

/**
 * The request source for a cover of [source]: a manga source's own client and headers, as upstream does, and for a
 * novel source the host novel network's client and headers, so its covers share the cookies, Cloudflare clearance
 * and rate limit of its pages. Anything else, including a novel source with no host network, gets null and is fetched
 * with the app's plain client and no source headers, so no source's headers ever reach another source's covers.
 */
internal fun coverRequestSourceFor(source: Source?, novelNetwork: HostNovelNetwork?): CoverRequestSource? = when {
    source is HttpSource -> CoverRequestSource(source.client, source.headers)
    source is NovelSourceAdapter && novelNetwork != null ->
        CoverRequestSource(novelNetwork.coverClient, novelNetwork.sourceHeaders())
    else -> null
}
