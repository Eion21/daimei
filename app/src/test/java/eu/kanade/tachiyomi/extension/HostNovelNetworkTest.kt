package eu.kanade.tachiyomi.extension

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import mihon.app.di.HostNovelNetwork
import mihon.app.di.PerHostRateLimiter
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The failure contract of the host network, which is the part a caller cannot see any other way.
 *
 * The whole reason this class exists is to make "the fetch failed" and "the page was empty"
 * distinguishable, so the tests pin exactly that: a successful response yields its body, and both a
 * non-2xx response and a transport error throw rather than resolving to an empty string. A version of
 * this that swallowed the failure was how a chapter page got cached as an empty chapter and left a
 * black screen, which is the regression these assertions guard.
 *
 * Failure tests mock OkHttp at its boundary ([OkHttpClient], [Call]) with real [Response] bodies.
 * Header, cookie, timeout and rate-limit tests run against MockWebServer to verify what reaches the wire.
 */
class HostNovelNetworkTest {

    @Test
    fun `a successful response returns its body`() {
        val network = networkReturning(response(200, "chapter text"))

        val body = runBlocking { network.fetch("http://example.com/chapter") }

        assertEquals("chapter text", body)
    }

    @Test
    fun `a non-2xx response throws instead of returning an empty body`() {
        val network = networkReturning(response(404, "not found"))

        assertThrows(IOException::class.java) {
            runBlocking { network.fetch("http://example.com/missing") }
        }
    }

    @Test
    fun `a transport failure throws instead of returning an empty body`() {
        val call = mockk<Call>()
        every { call.execute() } throws IOException("connection refused")
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call

        assertThrows(IOException::class.java) {
            runBlocking { HostNovelNetwork(client).fetch("http://example.com/down") }
        }
    }

    /**
     * The one assertion that defends `fetchBytes` from being reimplemented on top of the text path.
     * A `body.string()` decode turns every byte here that is not valid UTF-8 into U+FFFD, so the
     * served bytes and the returned bytes differ the moment `.string()` replaces `.bytes()`. This is
     * the whole reason `fetchBytes` exists: a PDF is a binary body, and a text round-trip corrupts it.
     */
    @Test
    fun `fetchBytes returns the served bytes unchanged, including non-UTF-8 bytes`() {
        val bytes = byteArrayOf(0x00, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x41)
        val network = networkReturning(responseBytes(200, bytes))

        val body = runBlocking { network.fetchBytes("http://example.com/book.pdf") }

        assertArrayEquals(bytes, body)
    }

    @Test
    fun `fetchBytes throws on a non-2xx response instead of returning an empty array`() {
        val network = networkReturning(responseBytes(404, byteArrayOf(1, 2, 3)))

        assertThrows(IOException::class.java) {
            runBlocking { network.fetchBytes("http://example.com/missing.pdf") }
        }
    }

    @Test
    fun `the host User-Agent wins and Host and Cookie cannot be set, for text and byte fetches`() {
        for (fetchBytes in listOf(false, true)) {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().code(200).body("chapter text").build())
                val jar = MemoryCookieJar().apply { put(server.url("/"), "session=jar") }
                val network = HostNovelNetwork(OkHttpClient.Builder().cookieJar(jar).build()) { "Browser-UA/1.0" }
                val headers = mapOf(
                    "uSeR-aGeNt" to "Extension-UA/1.0",
                    "host" to "elsewhere.invalid",
                    "Cookie" to "planted=1",
                    "Referer" to "https://referrer.invalid/novel",
                    "X-Novel-Test" to "caller-value",
                )

                val url = server.url("/chapter").toString()
                if (fetchBytes) {
                    runBlocking { network.fetchBytes(url, headers) }
                } else {
                    runBlocking { network.fetch(url, headers) }
                }

                val recorded = server.takeRequest().headers
                assertEquals(listOf("Browser-UA/1.0"), recorded.values("User-Agent"))
                assertEquals(listOf("${server.hostName}:${server.port}"), recorded.values("Host"))
                assertEquals(listOf("session=jar"), recorded.values("Cookie"), "only the shared jar's cookies")
                assertEquals(listOf("https://referrer.invalid/novel"), recorded.values("Referer"))
                assertEquals(listOf("caller-value"), recorded.values("X-Novel-Test"))
            }
        }
    }

    @Test
    fun `cookies a site sets go to the shared jar and come back on the next request`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder().code(200).addHeader("Set-Cookie", "clearance=ok; Path=/").body("a").build(),
            )
            server.enqueue(MockResponse.Builder().code(200).body("b").build())
            val jar = MemoryCookieJar()
            val network = HostNovelNetwork(OkHttpClient.Builder().cookieJar(jar).build()) { "Browser-UA/1.0" }

            runBlocking { network.fetch(server.url("/first").toString()) }
            runBlocking { network.fetch(server.url("/second").toString()) }

            assertEquals(emptyList<String>(), server.takeRequest().headers.values("Cookie"))
            assertEquals(listOf("clearance=ok"), server.takeRequest().headers.values("Cookie"))
            assertEquals(listOf("clearance=ok"), jar.saved.map { "${it.name}=${it.value}" })
        }
    }

    @Test
    fun `the derived client keeps the shared jar and interceptors and leaves the shared client untouched`() {
        val jar = MemoryCookieJar()
        val marker = Interceptor { it.proceed(it.request()) }
        val shared = OkHttpClient.Builder()
            .cookieJar(jar)
            .addInterceptor(marker)
            .callTimeout(2, TimeUnit.MINUTES)
            .build()
        val limiter = PerHostRateLimiter()

        val derived = HostNovelNetwork.clientFrom(shared, limiter)

        assertSame(jar, derived.cookieJar)
        assertEquals(listOf(marker, limiter), derived.interceptors)
        assertEquals(listOf(marker), shared.interceptors, "the shared client must not gain the novel interceptors")
        assertEquals(120_000, shared.callTimeoutMillis)
        assertEquals(30_000, derived.connectTimeoutMillis)
        assertEquals(30_000, derived.readTimeoutMillis)
        assertEquals(30_000, derived.callTimeoutMillis)
    }

    @Test
    fun `a response that never arrives in time throws instead of hanging`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(200).body("late").headersDelay(2, TimeUnit.SECONDS).build())
            val client = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()

            assertThrows(IOException::class.java) {
                runBlocking { HostNovelNetwork(client).fetch(server.url("/slow").toString()) }
            }
        }
    }

    @Test
    fun `the fourth request to one host in a second waits, through the real client`() {
        val clock = FakeClock()
        val limiter = PerHostRateLimiter(clock = clock::now, sleep = clock::sleep)
        MockWebServer().use { server ->
            server.start()
            repeat(4) { server.enqueue(MockResponse.Builder().code(200).body("ok").build()) }
            val network = HostNovelNetwork(OkHttpClient.Builder().addInterceptor(limiter).build()) { "UA" }

            repeat(4) { runBlocking { network.fetch(server.url("/p$it").toString()) } }

            assertEquals(4, server.requestCount)
            assertEquals(listOf(1_000_000_000L), clock.sleeps)
        }
    }

    private fun networkReturning(response: Response): HostNovelNetwork {
        val call = mockk<Call>()
        every { call.execute() } returns response
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } returns call
        return HostNovelNetwork(client)
    }

    private fun response(code: Int, body: String): Response = Response.Builder()
        .request(Request.Builder().url("http://example.com/chapter").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(ResponseBody.create(null, body.toByteArray()))
        .build()

    private fun responseBytes(code: Int, body: ByteArray): Response = Response.Builder()
        .request(Request.Builder().url("http://example.com/book.pdf").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(ResponseBody.create(null, body))
        .build()

    private class MemoryCookieJar : CookieJar {
        val saved = mutableListOf<Cookie>()

        fun put(url: HttpUrl, cookie: String) {
            saved += checkNotNull(Cookie.parse(url, cookie))
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            saved += cookies
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> = saved.filter { it.matches(url) }
    }

    private class FakeClock {
        var nanos = 0L
        val sleeps = mutableListOf<Long>()
        fun now() = nanos
        fun sleep(duration: Long) {
            sleeps += duration
            nanos += duration
        }
    }
}
