package eu.kanade.tachiyomi.extension.novel

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * One repository the user added. [official] marks the known Daimei catalog URL, whose packages keep the pinned
 * official signer check; it is never configured implicitly.
 */
internal data class NovelExtensionRepository(val url: String, val official: Boolean)

/** A verified decoded catalog entry together with the exact configured repository it was decoded from. */
internal data class NovelExtensionCatalogEntry(
    val repository: NovelExtensionRepository,
    val entry: NovelDistributionEntry,
    val catalogIdentity: String = "",
)

/** Combined view over every configured repository after [NovelExtensionRepositories.refreshCatalog]. */
internal data class NovelExtensionCatalog(
    val entries: List<NovelExtensionCatalogEntry>,
    val failedRepositories: List<NovelExtensionRepository>,
)

/**
 * Domain configuration of novel extension repositories: only catalog URLs the user added. Nothing is
 * configured by default, so which extensions (and which content) are available is always the user's choice.
 * It manages URLs and decoded catalog metadata only.
 *
 * This component has no install or trust authority: it never downloads, stages, trusts or installs
 * APKs, never registers signers, and never merges legacy manga extension repositories. The
 * enrollment gate's install path is refused; install and trust decisions stay in the existing
 * coordinator, policy and barrier layers.
 *
 * Every external URL is enrolled through the existing [NovelDistributionEnrollment] consent and URL
 * policy gate and saved only after its catalog was fetched and strictly decoded, with every decoded
 * entry revalidated. Saved URLs are normalized. The known official catalog URL is treated like any other:
 * present only when the user added it, and removable.
 *
 * ## Concurrency contract
 * All methods are blocking (storage, plus network in [addExternalRepository] and
 * [refreshCatalog]) and must be called from an IO dispatcher, never the Android main thread.
 * Instances are thread-safe: in-memory state is guarded by an internal lock while fetches run
 * outside it, so a slow catalog fetch never blocks [snapshot] or [removeExternalRepository].
 * Returned snapshots and catalogs are immutable values that may be read from any thread. Storage
 * failures propagate to the caller with the in-memory configuration rolled back to match storage.
 */
internal class NovelExtensionRepositories(
    private val storage: Storage,
    fetcher: Fetcher = networkFetcher(),
) {
    /** Blocking fetch of one repository's catalog. Implementations must not follow redirects. */
    fun interface Fetcher {
        fun fetch(repositoryUrl: String): NovelDistributionCatalog
    }

    /**
     * Durable storage of external repository URLs in configuration order. The host supplies the
     * Android adapter (for example SharedPreferences); this class owns normalization, ordering and
     * the official-URL invariant, and writes only URLs it validated itself.
     */
    interface Storage {
        fun loadExternalRepositoryUrls(): List<String>
        fun saveExternalRepositoryUrls(urls: List<String>)
    }

    sealed interface AddResult {
        /** The repository was fetched, verified and saved; its entries carry its provenance. */
        data class Added(
            val repository: NovelExtensionRepository,
            val entries: List<NovelExtensionCatalogEntry>,
        ) : AddResult

        /** No explicit user consent: nothing was fetched or saved. */
        data object Denied : AddResult

        /** The URL violates the enrollment policy: nothing was fetched or saved. */
        data object InvalidUrl : AddResult

        /** Already configured as official or external: nothing was fetched or saved. */
        data object AlreadyConfigured : AddResult

        /** The fetch failed or the catalog did not fully revalidate: nothing was saved. */
        data object FetchFailed : AddResult
    }

    private val lock = Any()
    private val external = LinkedHashSet<String>()
    private val gate = NovelDistributionEnrollment(
        object : NovelDistributionEnrollment.Backend {
            override fun enrollAndFetch(repositoryUrl: String): NovelDistributionCatalog =
                fetcher.fetch(repositoryUrl)

            override fun downloadAndStage(entry: NovelDistributionEntry, approvedOrigin: String): Nothing =
                throw UnsupportedOperationException("NovelExtensionRepositories has no install authority")
        },
    )

    init {
        for (raw in storage.loadExternalRepositoryUrls()) {
            val url = repositoryUrlOrNull(raw) ?: continue
            external.add(url)
        }
    }

    /** Immutable current configuration: the user-added URLs in configuration order; empty by default. */
    fun snapshot(): List<NovelExtensionRepository> = synchronized(lock) {
        external.map(::repositoryFor)
    }

    /**
     * Adds an external repository URL: enrolls it through the existing consent and URL policy gate,
     * fetches and strictly decodes its catalog, and saves the normalized URL only when every
     * decoded entry revalidates. [explicitConsent] must come from the user's add action.
     */
    fun addExternalRepository(rawUrl: String, explicitConsent: Boolean): AddResult {
        if (!explicitConsent) return AddResult.Denied
        val url = repositoryUrlOrNull(rawUrl) ?: return AddResult.InvalidUrl
        if (isConfigured(url)) return AddResult.AlreadyConfigured
        val enrolled = try {
            gate.enrollRepository(rawUrl, explicitConsent = true)
        } catch (_: Exception) {
            return AddResult.FetchFailed
        }
        val catalog = when (enrolled) {
            is NovelDistributionEnrollment.Result.Catalog -> enrolled.value
            NovelDistributionEnrollment.Result.Denied -> return AddResult.InvalidUrl
            // Unreachable: enrollRepository never stages and this backend refuses installs.
            NovelDistributionEnrollment.Result.Staged -> return AddResult.FetchFailed
        }
        val repository = repositoryFor(url)
        val entries = verifiedEntries(catalog, repository) ?: return AddResult.FetchFailed
        synchronized(lock) {
            if (!external.add(url)) return AddResult.AlreadyConfigured
            persistOrRollBack { external.remove(url) }
        }
        return AddResult.Added(repository, entries)
    }

    /** Removes one configured repository by its exact configured URL, the official catalog included. */
    fun removeExternalRepository(url: String): Boolean = synchronized(lock) {
        if (!external.remove(url)) return@synchronized false
        persistOrRollBack { external.add(url) }
        true
    }

    /**
     * Fetches every configured repository and returns all verified decoded entries, each tagged with
     * the exact configured repository it was decoded from. Repositories whose fetch, decode or
     * revalidation fails are reported in [NovelExtensionCatalog.failedRepositories] and contribute no
     * entries; they stay configured for a later retry.
     */
    fun refreshCatalog(): NovelExtensionCatalog {
        val entries = mutableListOf<NovelExtensionCatalogEntry>()
        val failed = mutableListOf<NovelExtensionRepository>()
        for (repository in snapshot()) {
            val catalog = try {
                // Configured repositories were explicitly consented at add time; repository
                // consent still confers no artifact or install authority.
                (gate.enrollRepository(repository.url, explicitConsent = true)
                    as? NovelDistributionEnrollment.Result.Catalog)?.value
            } catch (_: Exception) {
                null
            }
            val verified = catalog?.let { verifiedEntries(it, repository) }
            if (verified == null) failed.add(repository) else entries.addAll(verified)
        }
        return NovelExtensionCatalog(entries.toList(), failed.toList())
    }

    /** All decoded entries revalidated with their provenance, or null when any entry must not be used. */
    private fun verifiedEntries(
        catalog: NovelDistributionCatalog,
        repository: NovelExtensionRepository,
    ): List<NovelExtensionCatalogEntry>? {
        if (catalog.entries.any { !NovelDistributionCatalogCodec.isValidExpectation(it) }) return null
        return catalog.entries.map { NovelExtensionCatalogEntry(repository, it, catalog.repository) }
    }

    private fun persistOrRollBack(rollBack: () -> Unit) {
        try {
            storage.saveExternalRepositoryUrls(external.toList())
        } catch (failure: Exception) {
            rollBack()
            throw failure
        }
    }

    private fun isConfigured(url: String): Boolean = synchronized(lock) {
        external.contains(url)
    }

    private fun repositoryFor(url: String) = NovelExtensionRepository(url, official = url == OFFICIAL_REPOSITORY_URL)

    /**
     * Normalized form of a valid catalog URL, or null when it violates the policy. Mirrors the
     * private checks NovelDistributionEnrollment.enrollRepository enforces (its safeHttps predicate
     * cannot be shared without editing that file); keep in sync, never looser.
     */
    private fun repositoryUrlOrNull(raw: String): String? {
        if (raw.length > MAX_URL_LENGTH) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.fragment != null || url.host.endsWith('.')
        ) {
            return null
        }
        return url.toString()
    }

    companion object {
        /**
         * Known URL of the Daimei extensions catalog. Recognized only so its packages keep the pinned official
         * signer check when the user adds it; never configured by default.
         */
        const val OFFICIAL_REPOSITORY_URL =
            "https://raw.githubusercontent.com/Daimei-Extensions/extensions-repo/main/official/s39/catalog.json"

        private const val MAX_URL_LENGTH = 2048

        /** Default fetcher delegating to the hardened, redirect-refusing distribution transport. Blocking. */
        fun networkFetcher(client: NovelDistributionClient = NovelDistributionClient()): Fetcher = Fetcher(client::fetch)
    }
}
