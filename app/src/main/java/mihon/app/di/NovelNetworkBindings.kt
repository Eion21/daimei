package mihon.app.di

import app.novel.source.api.NovelNetwork
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper

/**
 * Publishes the host's [NovelNetwork] so it can be injected where an extension is loaded.
 *
 * The load runs in [eu.kanade.tachiyomi.extension.ExtensionManager], which is a graph node. Giving the
 * network a binding here is what lets the manager receive it and hand it to the loader instead of the
 * loader reaching for a global singleton.
 */
@ContributesTo(AppScope::class)
@BindingContainer
object NovelNetworkBindings {

    /** One instance, so every novel source and every novel cover share one cookie jar view and one rate limit. */
    @Provides
    @SingleIn(AppScope::class)
    fun hostNovelNetwork(networkHelper: NetworkHelper): HostNovelNetwork = HostNovelNetwork(networkHelper)

    @Provides
    fun novelNetwork(host: HostNovelNetwork): NovelNetwork = host
}
