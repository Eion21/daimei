package eu.kanade.tachiyomi.data.coil

import app.novel.source.demo.DemoSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.novel.NovelSourceAdapter
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import mihon.app.di.HostNovelNetwork
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class CoverRequestSourceTest {

    private val novelClient = OkHttpClient()
    private val novelNetwork = HostNovelNetwork(novelClient) { "Browser-UA/1.0" }

    @Test
    fun `a manga source's cover keeps that source's own client and headers`() {
        val client = OkHttpClient()
        val headers = Headers.headersOf("Referer", "https://manga.invalid/")
        val source = mockk<HttpSource> {
            every { this@mockk.client } returns client
            every { this@mockk.headers } returns headers
        }

        val request = coverRequestSourceFor(source, novelNetwork)!!

        assertSame(client, request.client)
        assertEquals(headers, request.headers)
    }

    @Test
    fun `a novel source's cover goes through the host novel network with its headers`() {
        val request = coverRequestSourceFor(NovelSourceAdapter(DemoSource()), novelNetwork)!!

        assertSame(novelClient, request.client)
        assertEquals(listOf("Browser-UA/1.0"), request.headers.values("User-Agent"))
    }

    @Test
    fun `any other source, or a novel source without a host network, gets no source headers`() {
        assertNull(coverRequestSourceFor(mockk<Source>(), novelNetwork))
        assertNull(coverRequestSourceFor(null, novelNetwork))
        assertNull(coverRequestSourceFor(NovelSourceAdapter(DemoSource()), null))
    }
}
