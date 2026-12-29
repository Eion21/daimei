// Modified for Daimei; see MODIFICATIONS.md.

package eu.kanade.tachiyomi.extension

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import app.novel.runtime.SourceRegistry
import app.novel.source.api.NovelNetwork
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.api.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.extension.novel.NovelSourceSettlement
import eu.kanade.tachiyomi.extension.novel.declaredNovelSourceIds
import eu.kanade.tachiyomi.extension.novel.rejectNovelSourceConflicts
import eu.kanade.tachiyomi.extension.util.ExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.util.ExtensionInstaller
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.extension.novel.NovelExecutionBarrier
import eu.kanade.tachiyomi.extension.novel.NovelExecutionHoldStore
import eu.kanade.tachiyomi.source.novel.NovelSourceAdapter
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import mihon.domain.extension.interactor.UpdateExtensionStores
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.model.StubSource
import tachiyomi.i18n.MR
import java.util.Locale

/**
 * Reject the entire legacy manga catalog protocol before it enters novel discovery. Its [entries] have no
 * novel kind or novel API metadata, so neither a package name nor extensionLib can prove compatibility.
 * A separately supported novel catalog consumer is required; this does not activate one or delete stores.
 */
internal fun novelEntriesFromLegacyMangaCatalog(
    entries: List<Extension.Available>,
): List<Extension.Available> = emptyList()

/**
 * The manager of extensions installed as another apk which extend the available sources. It handles
 * the retrieval of remotely available extensions as well as installing, updating and removing them.
 * To avoid malicious distribution, every extension must be signed and it will only be loaded if its
 * signature is trusted, otherwise the user will be prompted with a warning to trust it before being
 * loaded.
 */
@Inject
@SingleIn(AppScope::class)
class ExtensionManager(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val context: Context,
    private val preferences: SourcePreferences,
    private val trustExtension: TrustExtension,
    private val extensionStoreRepository: ExtensionStoreRepository,
    private val updateExtensionStores: UpdateExtensionStores,
    private val installer: ExtensionInstaller,
    private val extensionUpdateNotifier: ExtensionUpdateNotifier,
    private val sourceRegistry: SourceRegistry,
    private val novelNetwork: NovelNetwork,
) {

    private val initialized = CompletableDeferred<Unit>()

    // A full load replaces both maps, so install events wait for it and apply on top instead of being overwritten
    private val loadMutex = Mutex()

    // The string ids of the novel sources this manager registered into [sourceRegistry]. Tracked so a reload can
    // retract the ones whose extension stopped being loaded without ever touching the sources the graph registered
    // itself (the Demo and HTTP ones). Guarded by [loadMutex], which every caller already holds.
    private val registeredNovelSourceIds = mutableSetOf<String>()

    /** Which package registered each novel source id this session; see [rejectNovelSourceConflicts]. */
    private val novelSourceOwners = mutableMapOf<String, String>()

    @Volatile
    private var stores = emptyList<ExtensionStore>()

    private val loadedExtensionMapFlow = MutableStateFlow(emptyMap<String, Extension.Loaded>())
    val loadedExtensionsFlow = loadedExtensionMapFlow.mapExtensionsWhenInitialized()

    // Every store's listing, since more than one store can list the same extension
    private val availableExtensionListFlow = MutableStateFlow(emptyList<Extension.Available>())

    // Stores sharing a signing key serve the same apks, so only the newest of their listings is shown. Stores
    // with different keys offer different apks, each installable, so each keeps its own.
    val availableExtensionsFlow = availableExtensionListFlow
        .map { extensions ->
            extensions
                .groupBy { it.pkgName to it.store.signingKey }
                .values
                .map { listings ->
                    listings.maxWith(compareBy<Extension.Available> { it.versionCode }.thenBy { it.libVersion })
                }
        }
        .stateIn(scope, SharingStarted.Lazily, emptyList())

    private val notLoadedExtensionMapFlow = MutableStateFlow(emptyMap<String, Extension.NotLoaded>())
    val notLoadedExtensionsFlow = notLoadedExtensionMapFlow.mapExtensionsWhenInitialized()

    init {
        // Hand the network to the loader before the first load can run. The loader keeps it so the install
        // receiver path — which instantiates a source through the platform's broadcast machinery, with no
        // caller able to pass a parameter — binds the same network. Installing it here is what guarantees
        // there is never an extension instance that got registered without one.
        ExtensionLoader.installNovelNetwork(novelNetwork)

        scope.launch(Dispatchers.IO) {
            loadExtensions()
            ExtensionInstallReceiver(InstallationListener(), scope).register(context)

            // Everything the load decision rests on can change while running, so decide again
            merge(
                trustExtension.changes(),
                preferences.enabledContentWarnings.changes().distinctUntilChanged().drop(1).map {},
                preferences.applyContentWarningsToInstalled.changes().distinctUntilChanged().drop(1).map {},
            )
                .collectLatest { loadExtensions() }
        }

        // Extensions are only reloaded when the set of signing keys changes, which misses a store being
        // removed while another with the same key stays, or a store being renamed
        scope.launch(Dispatchers.IO) {
            initialized.await()
            extensionStoreRepository.getAllAsFlow().collect(::assignStores)
        }
    }

    private var subLanguagesEnabledOnFirstRun = preferences.enabledLanguages.isSet()

    suspend fun getLoadedExtensions(): List<Extension.Loaded> {
        initialized.await()
        return loadedExtensionMapFlow.value.values.toList()
    }

    suspend fun getNotLoadedExtensions(): List<Extension.NotLoaded> {
        initialized.await()
        return notLoadedExtensionMapFlow.value.values.toList()
    }

    suspend fun getExtensionPackage(sourceId: Long): String? {
        return getLoadedExtensions().find { extension ->
            extension.sources.any { it.id == sourceId }
        }
            ?.pkgName
    }

    fun getExtensionPackageAsFlow(sourceId: Long): Flow<String?> {
        return loadedExtensionsFlow.map { extensions ->
            extensions.find { extension ->
                extension.sources.any { it.id == sourceId }
            }
                ?.pkgName
        }
    }

    private var availableExtensionsSourcesData: Map<Long, StubSource> = emptyMap()

    private fun setupAvailableExtensionsSourcesDataMap(extensions: List<Extension.Available>) {
        if (extensions.isEmpty()) return
        availableExtensionsSourcesData = extensions
            .flatMap { ext -> ext.sources.map { it.toStubSource() } }
            .associateBy { it.id }
    }

    fun getSourceData(id: Long) = availableExtensionsSourcesData[id]

    /**
     * Loads and registers the installed extensions. Safe to call again: every extension is judged
     * again, so one can move between loaded and not loaded in either direction, while extensions
     * that still pass keep the instances they already had.
     */
    private suspend fun loadExtensions() = loadMutex.withLock {
        try {
            val extensions = ExtensionLoader.loadExtensions(context, loadedExtensionMapFlow.value)

            val settled = settleNovelSources(extensions.filterIsInstance<Extension.Loaded>())
            loadedExtensionMapFlow.value = settled.loaded.associateBy { it.pkgName }

            notLoadedExtensionMapFlow.value = (extensions.filterIsInstance<Extension.NotLoaded>() + settled.rejected)
                .associateBy { it.pkgName }

            syncNovelSources(loadedExtensionMapFlow.value.values)

            // Newly loaded extensions have no status derived from the store index yet
            refreshStatuses()
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to load extensions" }
        } finally {
            // Release anything waiting on the extensions whether or not the load worked
            initialized.complete(Unit)
        }
    }

    /**
     * Finds the available extensions in the stores and updates [availableExtensionListFlow].
     */
    suspend fun findAvailableExtensions() {
        val extensions: List<Extension.Available> = try {
            fetchExtensions()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) { context.toast(MR.strings.extension_api_error) }
            return
        }

        setAvailableExtensions(extensions)
    }

    /**
     * Refreshes the stores and their listings like [findAvailableExtensions], then notifies about the
     * installed extensions that have an update. Stays silent when the stores can't be reached.
     */
    suspend fun checkForUpdates() {
        val extensions = try {
            updateExtensionStores()
            fetchExtensions()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            return
        }

        initialized.await()
        setAvailableExtensions(extensions)

        val names = (loadedExtensionMapFlow.value.values + notLoadedExtensionMapFlow.value.values)
            .filter { it.hasUpdate }
            .map { it.name }
        if (names.isNotEmpty()) {
            extensionUpdateNotifier.promptUpdates(names)
        }
    }

    private suspend fun fetchExtensions(): List<Extension.Available> {
        return extensionStoreRepository.fetchExtensions()
    }

    private fun setAvailableExtensions(extensions: List<Extension.Available>) {
        val novelExtensions = novelEntriesFromLegacyMangaCatalog(extensions)
        enableAdditionalSubLanguages(novelExtensions)

        availableExtensionListFlow.value = novelExtensions
        refreshStatuses()
        setupAvailableExtensionsSourcesDataMap(novelExtensions)
    }

    /**
     * Enables the additional sub-languages in the app first run. This addresses
     * the issue where users still need to enable some specific languages even when
     * the device language is inside that major group. As an example, if a user
     * has a zh device language, the app will also enable zh-Hans and zh-Hant.
     *
     * If the user have already changed the enabledLanguages preference value once,
     * the new languages will not be added to respect the user enabled choices.
     */
    private fun enableAdditionalSubLanguages(extensions: List<Extension.Available>) {
        if (subLanguagesEnabledOnFirstRun || extensions.isEmpty()) {
            return
        }

        // Use the source lang as some aren't present on the extension level.
        val availableLanguages = extensions
            .flatMap(Extension.Available::sources)
            .distinctBy(Extension.Available.Source::lang)
            .map(Extension.Available.Source::lang)

        val deviceLanguage = Locale.getDefault().language
        val defaultLanguages = preferences.enabledLanguages.defaultValue()
        val languagesToEnable = availableLanguages.filter {
            it != deviceLanguage && it.startsWith(deviceLanguage)
        }

        preferences.enabledLanguages.set(defaultLanguages + languagesToEnable)
        subLanguagesEnabledOnFirstRun = true
    }

    /**
     * Returns a flow of the installation process for the given extension. It will complete
     * once the extension is installed or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The extension to be installed.
     */
    fun installExtension(extension: Extension.Available): Flow<InstallStep> {
        return installer.downloadAndInstall(extension)
    }

    /**
     * Returns a flow of the installation process for the given extension. It will complete
     * once the extension is updated or throws an error. The process will be canceled if
     * unsubscribed before its completion.
     *
     * @param extension The extension to be updated.
     */
    fun updateExtension(extension: Extension.Installed): Flow<InstallStep> {
        val update = extension.findUpdate(availableExtensionListFlow.value) ?: return emptyFlow()
        val isUpdateForPrivatelyInstalled = !extension.isShared
        return installer.downloadAndInstall(update, isUpdateForPrivatelyInstalled)
    }

    fun cancelInstallUpdateExtension(extension: Extension) {
        installer.cancelInstall(extension.pkgName)
    }

    /**
     * Sets to "installing" status of an extension installation.
     *
     * @param downloadId The id of the download.
     */
    fun setInstalling(downloadId: Long) {
        installer.updateInstallStep(downloadId, InstallStep.Installing)
    }

    fun updateInstallStep(downloadId: Long, step: InstallStep) {
        installer.updateInstallStep(downloadId, step)
    }

    /**
     * Uninstalls the extension that matches the given package name.
     *
     * @param extension The extension to uninstall.
     */
    fun uninstallExtension(extension: Extension.Installed) {
        installer.uninstallApk(extension.pkgName)
    }

    /** Explicit post-consent reload. It grants no trust and observes only a loaded novel source. */
    @Suppress("DEPRECATION")
    internal suspend fun reloadNovelAfterExecutionConsent(packageName: String, versionCode: Long): Boolean {
        fun matchesInstalled(): Boolean = try {
            val info = context.packageManager.getPackageInfo(packageName, PackageManager.GET_CONFIGURATIONS)
            val features = info.reqFeatures?.mapNotNull { it.name }.orEmpty()
            info.packageName == packageName && versionCode > 0 &&
                PackageInfoCompat.getLongVersionCode(info) == versionCode &&
                "app.novel.extension" in features && "tachiyomi.extension" !in features
        } catch (_: Exception) {
            false
        }
        if (!matchesInstalled()) return false
        loadExtensions()
        if (!matchesInstalled()) return false
        return loadedExtensionMapFlow.value[packageName]?.let { extension ->
            extension.versionCode == versionCode && extension.sources.any { it is NovelSourceAdapter }
        } == true
    }

    /**
     * Revoke the process-local execution lease for an exact managed package/version, then reload
     * so the source is retracted without uninstalling the extension or removing its data. The
     * durable hold record stays DENY, so the package remains blocked after restart.
     */
    @Suppress("DEPRECATION")
    internal suspend fun revokeNovelExecutionConsent(packageName: String, versionCode: Long): Boolean {
        val info = try {
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_CONFIGURATIONS)
        } catch (_: Exception) {
            return false
        }
        val features = info.reqFeatures?.mapNotNull { it.name }.orEmpty()
        if (info.packageName != packageName || versionCode <= 0 ||
            PackageInfoCompat.getLongVersionCode(info) != versionCode ||
            "app.novel.extension" !in features || "tachiyomi.extension" in features
        ) {
            return false
        }
        val store = NovelExecutionBarrier.store(context) as? NovelExecutionHoldStore ?: return false
        if (!store.revokeExecution(packageName, versionCode)) return false
        loadExtensions()
        return loadedExtensionMapFlow.value[packageName]?.let { extension ->
            extension.versionCode == versionCode && extension.sources.any { it is NovelSourceAdapter }
        } != true
    }

    /**
     * Adds the given extension to the list of trusted extensions. It also loads in background the
     * now trusted extensions.
     *
     * @param extension the extension to trust
     */
    fun trust(extension: Extension.NotLoaded) {
        val reason = extension.reason as? Extension.NotLoaded.Reason.Untrusted ?: return
        notLoadedExtensionMapFlow.value[extension.pkgName] ?: return

        // Loading it again is left to the reload triggered by the trust change
        trustExtension.trust(extension.pkgName, extension.versionCode, reason.signatureHash)
    }

    /**
     * Makes the novel sources an extension contributes reachable from [SourceRegistry].
     *
     * A novel-source apk declares an `app.novel.source.api.NovelSource`, which the loader hands back wrapped in a
     * [NovelSourceAdapter]. Registering the wrapped source here is what lets `GetEnabledSources` — which reads the
     * registry, not the extension list, to keep a novel source regardless of language — see an extension-installed
     * novel exactly like one this build ships with. Registering and retracting go through the registry's observable
     * surface, so a source that arrives while the app runs is picked up without a restart.
     *
     * Only the ids this manager registered are retracted, so the sources the graph itself registered are untouched.
     */
    private fun syncNovelSources(extensions: Collection<Extension.Loaded>) {
        val novelSources = extensions
            .flatMap { it.sources }
            .filterIsInstance<NovelSourceAdapter>()
            .map { it.novelSource }
            .distinctBy { it.info.id }
        val currentIds = novelSources.mapTo(mutableSetOf()) { it.info.id }

        (registeredNovelSourceIds - currentIds).forEach(sourceRegistry::unregister)
        novelSources.forEach(sourceRegistry::register)

        registeredNovelSourceIds.clear()
        registeredNovelSourceIds += currentIds

        novelSourceOwners.clear()
        for (extension in extensions) {
            declaredNovelSourceIds(extension).forEach { novelSourceOwners[it] = extension.pkgName }
        }
    }

    /** Applies [rejectNovelSourceConflicts] against this session's owners and the app's own sources. */
    private fun settleNovelSources(loaded: Collection<Extension.Loaded>): NovelSourceSettlement {
        val reserved = sourceRegistry.all().mapTo(mutableSetOf()) { it.info.id } - registeredNovelSourceIds
        return rejectNovelSourceConflicts(loaded, novelSourceOwners, reserved).also { settled ->
            settled.rejected.forEach {
                logcat(LogPriority.WARN) { "Extension ${it.pkgName} refused: ${it.reason}" }
            }
        }
    }

    /**
     * Unregisters the extension in this and the source managers given its package name. Note this
     * method is called for every uninstalled application in the system.
     *
     * @param pkgName The package name of the uninstalled application.
     */
    private fun unregisterExtension(pkgName: String) {
        loadedExtensionMapFlow.update { it - pkgName }
        notLoadedExtensionMapFlow.update { it - pkgName }
    }

    /**
     * Listener which receives events of the extensions being installed, updated or removed.
     */
    private inner class InstallationListener : ExtensionInstallReceiver.Listener {

        override suspend fun onExtensionLoaded(extension: Extension.Loaded) = loadMutex.withLock {
            val others = loadedExtensionMapFlow.value.values.filter { it.pkgName != extension.pkgName }
            val settled = settleNovelSources(others + extension)
            loadedExtensionMapFlow.value = settled.loaded.associateBy { it.pkgName }
            notLoadedExtensionMapFlow.update { current ->
                current - settled.loaded.map { it.pkgName }.toSet() + settled.rejected.associateBy { it.pkgName }
            }
            syncNovelSources(loadedExtensionMapFlow.value.values)
            refreshStatuses()
        }

        override suspend fun onExtensionNotLoaded(extension: Extension.NotLoaded) = loadMutex.withLock {
            loadedExtensionMapFlow.update { it - extension.pkgName }
            notLoadedExtensionMapFlow.update { it + extension }
            syncNovelSources(loadedExtensionMapFlow.value.values)
            refreshStatuses()
        }

        override suspend fun onPackageUninstalled(pkgName: String) = loadMutex.withLock {
            ExtensionLoader.uninstallPrivateExtension(context, pkgName)
            // A reinstall of the same package must ask for execution consent again.
            NovelExecutionBarrier.store(context).forgetUninstalled(pkgName)
            unregisterExtension(pkgName)
            syncNovelSources(loadedExtensionMapFlow.value.values)
            updatePendingUpdatesCount()
            // An extension refused for sharing a source id with this one may now load on its own.
            val refusedForConflict = notLoadedExtensionMapFlow.value.values
                .any { it.reason is Extension.NotLoaded.Reason.DuplicateSource }
            if (refusedForConflict) {
                scope.launch(Dispatchers.IO) { loadExtensions() }
            }
        }
    }

    /**
     * Derives what the store listings say about every installed extension, loaded or not. Without any
     * listing there's nothing to derive from, so they're left as they are rather than marked obsolete.
     */
    private fun refreshStatuses() {
        val available = availableExtensionListFlow.value
        if (available.isNotEmpty()) {
            loadedExtensionMapFlow.update { current ->
                current.mapValues { (_, extension) ->
                    val listing = extension.findListing(available)
                    extension.copy(
                        hasUpdate = extension.findUpdate(available) != null,
                        isObsolete = listing == null,
                        store = if (stores.isEmpty()) extension.store else extension.pickStore(),
                    )
                }
            }
            notLoadedExtensionMapFlow.update { current ->
                current.mapValues { (_, extension) ->
                    extension.copy(
                        hasUpdate = extension.findUpdate(available) != null,
                        store = if (stores.isEmpty()) extension.store else extension.pickStore(),
                    )
                }
            }
        }
        updatePendingUpdatesCount()
    }

    /**
     * Several stores can share a signing key, so one that lists the extension names where it comes from better
     * than whichever of them was added first.
     */
    private fun Extension.Installed.pickStore(): ExtensionStore? {
        val signingStores = stores.filter { it.signingKey in signatures }
        val listedBy = availableExtensionListFlow.value
            .filter { it.pkgName == pkgName }
            .mapTo(HashSet()) { it.store.indexUrl }
        return signingStores.firstOrNull { it.indexUrl in listedBy } ?: signingStores.firstOrNull()
    }

    private fun assignStores(stores: List<ExtensionStore>) {
        this.stores = stores
        loadedExtensionMapFlow.update { extensions ->
            extensions.mapValues { (_, extension) -> extension.copy(store = extension.pickStore()) }
        }
        notLoadedExtensionMapFlow.update { extensions ->
            extensions.mapValues { (_, extension) -> extension.copy(store = extension.pickStore()) }
        }
    }

    private fun updatePendingUpdatesCount() {
        val pendingUpdateCount = (loadedExtensionMapFlow.value.values + notLoadedExtensionMapFlow.value.values)
            .count { it.hasUpdate }
        preferences.extensionUpdatesCount.set(pendingUpdateCount)
        if (pendingUpdateCount == 0) {
            extensionUpdateNotifier.dismiss()
        }
    }

    private operator fun <T : Extension> Map<String, T>.plus(extension: T) = plus(extension.pkgName to extension)

    /**
     * Extensions are loaded in the background, so this flow only starts emitting once that finished.
     */
    private fun <T : Extension> StateFlow<Map<String, T>>.mapExtensionsWhenInitialized(): Flow<List<T>> {
        return onStart { initialized.await() }.map { it.values.toList() }
    }
}
