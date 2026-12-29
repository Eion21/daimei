package mihon.app.di

import app.novel.source.api.NovelNetwork
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The host's [NovelNetwork]: it owns the socket and the failure semantics for every novel extension.
 *
 * It lives beside [NovelNetworkBindings] rather than in a feature package because that binding is what
 * publishes it to the graph, and nothing outside the graph is meant to construct it.
 *
 * In production the client is derived from the app's [NetworkHelper] client with `newBuilder()`, so a novel source
 * gets what a manga source gets — the cookie jar shared with WebView, Cloudflare challenge solving, DNS over HTTPS
 * and the configurable browser `User-Agent` — without mutating the shared instance. Added on top: [PerHostRateLimiter]
 * and this class's own timeouts.
 *
 * Decisions made here and nowhere else:
 *
 * 1. The offload to [Dispatchers.IO]. OkHttp's `execute` is blocking, and putting the offload in the one
 *    implementation spares each extension author from having to remember it (decision D4).
 * 2. The failure contract: a transport error or a non-2xx response throws. A failed fetch must never come back as
 *    an empty body, because an empty body and a successful empty page are then the same value. The contract holds
 *    for both [fetch] and [fetchBytes].
 * 3. The header policy, applied by [requestFor] to both fetches: the host's `User-Agent` always wins, an extension
 *    can never set `Host`, and an extension `Cookie` header is dropped — cookies come from the shared cookie jar
 *    only, so an extension cannot plant or replay a session the user never had. Every other header, `Referer`
 *    included, is the extension's.
 */
class HostNovelNetwork internal constructor(
    private val client: OkHttpClient,
    private val userAgent: () -> String,
) : NovelNetwork {

    /** Test and fixture constructor: a plain client with the bounded timeouts and the fixed [USER_AGENT]. */
    constructor(client: OkHttpClient = defaultClient()) : this(client, { USER_AGENT })

    /** Production constructor: see the class documentation. */
    constructor(networkHelper: NetworkHelper) : this(
        clientFrom(networkHelper.client, PerHostRateLimiter()),
        networkHelper::defaultUserAgentProvider,
    )

    /** The client novel covers are fetched with, so they share cookies, Cloudflare and the rate limit. */
    val coverClient: OkHttpClient get() = client

    /** The headers this host sends for a novel source, which a cover of that source is fetched with. */
    fun sourceHeaders(): Headers = Headers.headersOf(USER_AGENT_HEADER, userAgent())

    override suspend fun fetch(url: String, headers: Map<String, String>): String = withContext(Dispatchers.IO) {
        client.newCall(requestFor(url, headers)).execute().use { response ->
            response.requireSuccessful(url)
            response.body.string()
        }
    }

    override suspend fun fetchBytes(url: String, headers: Map<String, String>): ByteArray = withContext(
        Dispatchers.IO,
    ) {
        client.newCall(requestFor(url, headers)).execute().use { response ->
            response.requireSuccessful(url)
            // `.bytes()` returns the body's bytes untouched. `.string()` must never be used here: it
            // decodes the body as text, replacing every non-UTF-8 byte and corrupting a binary body.
            response.body.bytes()
        }
    }

    /** The single place a request is built; see decision 3. */
    private fun requestFor(url: String, headers: Map<String, String>): Request = Request.Builder()
        .url(url)
        .apply {
            headers
                .filterKeys { name -> HOST_OWNED_HEADERS.none { it.equals(name, ignoreCase = true) } }
                .forEach { (name, value) -> header(name, value) }
        }
        .header(USER_AGENT_HEADER, userAgent())
        .build()

    /** The single place a non-2xx response is turned into the failure both fetches promise to throw. */
    private fun Response.requireSuccessful(url: String) {
        if (!isSuccessful) {
            throw IOException("HTTP $code fetching $url")
        }
    }

    companion object {
        /** The `User-Agent` of the plain test client; production uses the app's configurable browser one. */
        const val USER_AGENT = "Daimei-NovelExtension/1.2 (host-provided network)"

        private const val USER_AGENT_HEADER = "User-Agent"
        private const val TIMEOUT_SECONDS = 30L

        /** Headers an extension can never set; see decision 3. */
        private val HOST_OWNED_HEADERS = listOf(USER_AGENT_HEADER, "Host", "Cookie", "Cookie2")

        /**
         * Explicit, bounded timeouts. OkHttp's defaults are long enough that a request which will never be answered
         * looks like a hang instead of a failure, which is exactly the outcome the failure contract exists to avoid.
         */
        private fun OkHttpClient.Builder.boundedTimeouts() = connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().boundedTimeouts().build()

        /** Derives the novel client from [shared] without changing it. */
        internal fun clientFrom(shared: OkHttpClient, rateLimiter: PerHostRateLimiter): OkHttpClient = shared.newBuilder()
            .boundedTimeouts()
            .addInterceptor(rateLimiter)
            .build()
    }
}
