package eu.kanade.tachiyomi.extension.novel

import eu.kanade.tachiyomi.extension.novel.NovelExtensionRepositories.AddResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class NovelExtensionRepositoriesTest {
    private val digest = "a".repeat(64)
    private val officialUrl = NovelExtensionRepositories.OFFICIAL_REPOSITORY_URL
    private val official = NovelExtensionRepository(officialUrl, official = true)
    private val external = NovelExtensionRepository(EXTERNAL_URL, official = false)
    private val second = NovelExtensionRepository(SECOND_URL, official = false)

    private class RecordingStorage(initial: List<String> = emptyList()) : NovelExtensionRepositories.Storage {
        private val stored = initial.toMutableList()
        val saved = mutableListOf<List<String>>()
        var fail = false

        override fun loadExternalRepositoryUrls(): List<String> = stored.toList()

        override fun saveExternalRepositoryUrls(urls: List<String>) {
            check(!fail)
            stored.clear()
            stored.addAll(urls)
            saved.add(urls.toList())
        }
    }

    private class RecordingFetcher : NovelExtensionRepositories.Fetcher {
        val calls = mutableListOf<String>()
        val catalogs = mutableMapOf<String, NovelDistributionCatalog>()
        val failures = mutableMapOf<String, Exception>()

        override fun fetch(repositoryUrl: String): NovelDistributionCatalog {
            calls.add(repositoryUrl)
            failures[repositoryUrl]?.let { throw it }
            return requireNotNull(catalogs[repositoryUrl]) { "unexpected repository URL: $repositoryUrl" }
        }
    }

    private fun decodedCatalog(pkg: String): NovelDistributionCatalog = NovelDistributionCatalogCodec.decode(
        ("""{"protocol":"daimei-novel-distribution","schemaVersion":2,"repository":"test","extensions":[""" +
            """{"packageName":"$pkg","longVersionCode":1,"versionName":"1","novelApi":"1.1",""" +
            """"entryClasses":["$pkg.Source"],"minSdk":26,""" +
            """"artifact":{"url":"https://assets.example.org/$pkg.apk","size":1,"sha256":"$digest"},""" +
            """"currentSigners":["$digest"]}]}""").byteInputStream(),
    )

    /** Deliberately bypasses the decoder solely to exercise the revalidation boundary. */
    private fun forgedCatalog(vararg entries: NovelDistributionEntry): NovelDistributionCatalog {
        val type = NovelDistributionCatalogCodec::class.java.declaredClasses.single {
            it.simpleName == "DecodedCatalog"
        }
        val constructor = type.declaredConstructors.single()
        constructor.isAccessible = true
        return type.cast(constructor.newInstance("forged", entries.toList())) as NovelDistributionCatalog
    }

    @Test fun `nothing is configured by default`() {
        val storage = RecordingStorage()
        val repositories = NovelExtensionRepositories(storage, RecordingFetcher())

        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
        assertEquals(false, repositories.removeExternalRepository(officialUrl))
        assertEquals(emptyList<List<String>>(), storage.saved)
    }

    @Test fun `official catalog is only configured when the user adds it, and is removable`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        val catalog = decodedCatalog("app.novel.extension.example")
        fetcher.catalogs[officialUrl] = catalog
        val repositories = NovelExtensionRepositories(storage, fetcher)

        val added = repositories.addExternalRepository(officialUrl, explicitConsent = true) as AddResult.Added

        assertEquals(official, added.repository)
        assertEquals(listOf(official), repositories.snapshot())
        assertEquals(listOf(listOf(officialUrl)), storage.saved)
        assertEquals(true, repositories.removeExternalRepository(officialUrl))
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
        assertEquals(listOf(listOf(officialUrl), emptyList<String>()), storage.saved)
    }

    @Test fun `external repository is enrolled, verified and saved with its entries and provenance`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        val catalog = decodedCatalog("app.novel.extension.example")
        fetcher.catalogs[EXTERNAL_URL] = catalog
        val repositories = NovelExtensionRepositories(storage, fetcher)

        val added = repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = true) as AddResult.Added

        assertEquals(external, added.repository)
        assertEquals(listOf(NovelExtensionCatalogEntry(external, catalog.entries.single(), "test")), added.entries)
        assertSame(catalog.entries.single(), added.entries.single().entry)
        assertEquals(listOf(EXTERNAL_URL), fetcher.calls)
        assertEquals(listOf(listOf(EXTERNAL_URL)), storage.saved)
        assertEquals(listOf(external), repositories.snapshot())
    }

    @Test fun `repository without explicit consent fetches and saves nothing`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        fetcher.catalogs[EXTERNAL_URL] = decodedCatalog("app.novel.extension.example")
        val repositories = NovelExtensionRepositories(storage, fetcher)

        assertEquals(AddResult.Denied, repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = false))

        assertEquals(emptyList<String>(), fetcher.calls)
        assertEquals(emptyList<List<String>>(), storage.saved)
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
    }

    @Test fun `unsafe repository URLs are rejected before any fetch or storage write`() {
        val fetcher = RecordingFetcher()
        val storage = RecordingStorage()
        val repositories = NovelExtensionRepositories(storage, fetcher)
        val invalid = listOf(
            "http://repo.example.org/catalog.json",
            "https://user:pass@repo.example.org/catalog.json",
            "https://repo.example.org/catalog.json#fragment",
            "https://repo.example.org./catalog.json",
            "repo.example.org/catalog.json",
            "https://repo.example.org/" + "a".repeat(2048),
            "",
        )

        for (url in invalid) assertEquals(AddResult.InvalidUrl, repositories.addExternalRepository(url, true))

        assertEquals(emptyList<String>(), fetcher.calls)
        assertEquals(emptyList<List<String>>(), storage.saved)
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
    }

    @Test fun `already configured repository is not fetched or saved again`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        fetcher.catalogs[EXTERNAL_URL] = decodedCatalog("app.novel.extension.example")
        val repositories = NovelExtensionRepositories(storage, fetcher)
        repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = true)

        assertEquals(AddResult.AlreadyConfigured, repositories.addExternalRepository(EXTERNAL_URL, true))
        assertEquals(AddResult.AlreadyConfigured, repositories.addExternalRepository("HTTPS://REPO.EXAMPLE.ORG/catalog.json", true))

        assertEquals(1, fetcher.calls.size)
        assertEquals(1, storage.saved.size)
        assertEquals(listOf(external), repositories.snapshot())
    }

    @Test fun `failed catalog fetch leaves configuration unchanged and can be retried`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        fetcher.failures[EXTERNAL_URL] = NovelDistributionException(NovelDistributionError.SIZE)
        val repositories = NovelExtensionRepositories(storage, fetcher)

        assertEquals(AddResult.FetchFailed, repositories.addExternalRepository(EXTERNAL_URL, true))
        fetcher.failures[EXTERNAL_URL] = IOException("offline")
        assertEquals(AddResult.FetchFailed, repositories.addExternalRepository(EXTERNAL_URL, true))

        assertEquals(listOf(EXTERNAL_URL, EXTERNAL_URL), fetcher.calls)
        assertEquals(emptyList<List<String>>(), storage.saved)
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
    }

    @Test fun `catalog entry that fails revalidation is not saved`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        fetcher.catalogs[EXTERNAL_URL] = forgedCatalog(
            NovelInstallEvidenceTestFixtures.forgedExpectation(),
            NovelInstallEvidenceTestFixtures.forgedExpectation(url = "http://example.invalid/a.apk"),
        )
        val repositories = NovelExtensionRepositories(storage, fetcher)

        assertEquals(AddResult.FetchFailed, repositories.addExternalRepository(EXTERNAL_URL, true))

        assertEquals(listOf(EXTERNAL_URL), fetcher.calls)
        assertEquals(emptyList<List<String>>(), storage.saved)
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
    }

    @Test fun `removal persists immediately and ignores unknown or repeated URLs`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        fetcher.catalogs[EXTERNAL_URL] = decodedCatalog("app.novel.extension.example")
        val repositories = NovelExtensionRepositories(storage, fetcher)
        repositories.addExternalRepository(EXTERNAL_URL, true)

        assertEquals(true, repositories.removeExternalRepository(EXTERNAL_URL))
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
        assertEquals(listOf(listOf(EXTERNAL_URL), emptyList<String>()), storage.saved)
        assertEquals(false, repositories.removeExternalRepository(EXTERNAL_URL))
        assertEquals(false, repositories.removeExternalRepository("https://unknown.example.org/catalog.json"))
    }

    @Test fun `refreshCatalog tags each verified entry with its exact configured repository URL`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        val officialCatalog = decodedCatalog("app.novel.extension.matchanovels")
        val externalCatalog = decodedCatalog("app.novel.extension.skynovels")
        fetcher.catalogs[officialUrl] = officialCatalog
        fetcher.catalogs[EXTERNAL_URL] = externalCatalog
        val repositories = NovelExtensionRepositories(storage, fetcher)
        repositories.addExternalRepository(officialUrl, true)
        repositories.addExternalRepository(EXTERNAL_URL, true)
        fetcher.calls.clear()

        val refreshed = repositories.refreshCatalog()

        assertEquals(listOf(officialUrl, EXTERNAL_URL), fetcher.calls)
        assertEquals(
            listOf(
                NovelExtensionCatalogEntry(official, officialCatalog.entries.single(), "test"),
                NovelExtensionCatalogEntry(external, externalCatalog.entries.single(), "test"),
            ),
            refreshed.entries,
        )
        assertEquals(emptyList<NovelExtensionRepository>(), refreshed.failedRepositories)
    }

    @Test fun `refreshCatalog reports failing repositories and keeps only verified entries`() {
        val storage = RecordingStorage()
        val fetcher = RecordingFetcher()
        val officialCatalog = decodedCatalog("app.novel.extension.matchanovels")
        val validCatalog = decodedCatalog("app.novel.extension.skynovels")
        fetcher.catalogs[officialUrl] = officialCatalog
        fetcher.catalogs[EXTERNAL_URL] = validCatalog
        fetcher.catalogs[SECOND_URL] = validCatalog
        val repositories = NovelExtensionRepositories(storage, fetcher)
        repositories.addExternalRepository(officialUrl, true)
        repositories.addExternalRepository(EXTERNAL_URL, true)
        repositories.addExternalRepository(SECOND_URL, true)
        fetcher.failures[EXTERNAL_URL] = IOException("offline")
        fetcher.catalogs[SECOND_URL] = forgedCatalog(
            NovelInstallEvidenceTestFixtures.forgedExpectation(url = "http://example.invalid/a.apk"),
        )
        fetcher.calls.clear()

        val refreshed = repositories.refreshCatalog()

        assertEquals(listOf(officialUrl, EXTERNAL_URL, SECOND_URL), fetcher.calls)
        assertEquals(listOf(NovelExtensionCatalogEntry(official, officialCatalog.entries.single(), "test")), refreshed.entries)
        assertEquals(listOf(external, second), refreshed.failedRepositories)
    }

    @Test fun `stored URLs are sanitized on load and a stored official URL is recognized`() {
        val storage = RecordingStorage(
            listOf(
                "https://repo.example.org/catalog.json",
                "HTTPS://REPO.EXAMPLE.ORG/catalog.json",
                officialUrl,
                "http://insecure.example.org/catalog.json",
                "https://user:pass@repo.example.org/catalog.json",
                "not a url",
                "https://repo.example.org./catalog.json",
            ),
        )
        val repositories = NovelExtensionRepositories(storage, RecordingFetcher())

        assertEquals(listOf(external, official), repositories.snapshot())
        assertEquals(emptyList<List<String>>(), storage.saved)
    }

    @Test fun `snapshot stays observable while a fetch is in flight`() {
        val storage = RecordingStorage()
        val catalog = decodedCatalog("app.novel.extension.example")
        val fetching = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fetcher = NovelExtensionRepositories.Fetcher { repositoryUrl ->
            assertEquals(EXTERNAL_URL, repositoryUrl)
            fetching.countDown()
            assertTrue(release.await(10, TimeUnit.SECONDS))
            catalog
        }
        val repositories = NovelExtensionRepositories(storage, fetcher)
        val results = arrayOfNulls<AddResult>(1)
        val worker = thread {
            results[0] = repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = true)
        }

        assertTrue(fetching.await(10, TimeUnit.SECONDS))
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
        release.countDown()
        worker.join(10_000)
        assertTrue(results[0] is AddResult.Added)
        assertEquals(listOf(external), repositories.snapshot())
    }

    @Test fun `storage failure rolls back the in-memory configuration`() {
        val storage = RecordingStorage()
        storage.fail = true
        val fetcher = RecordingFetcher()
        fetcher.catalogs[EXTERNAL_URL] = decodedCatalog("app.novel.extension.example")
        val repositories = NovelExtensionRepositories(storage, fetcher)

        assertThrows(IllegalStateException::class.java) {
            repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = true)
        }
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
        storage.fail = false
        assertTrue(repositories.addExternalRepository(EXTERNAL_URL, explicitConsent = true) is AddResult.Added)

        storage.fail = true
        assertThrows(IllegalStateException::class.java) { repositories.removeExternalRepository(EXTERNAL_URL) }
        assertEquals(listOf(external), repositories.snapshot())
        storage.fail = false
        assertTrue(repositories.removeExternalRepository(EXTERNAL_URL))
        assertEquals(emptyList<NovelExtensionRepository>(), repositories.snapshot())
    }

    companion object {
        private const val EXTERNAL_URL = "https://repo.example.org/catalog.json"
        private const val SECOND_URL = "https://second.example.org/catalog.json"
    }
}
