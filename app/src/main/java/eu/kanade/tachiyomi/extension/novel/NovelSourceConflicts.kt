package eu.kanade.tachiyomi.extension.novel

import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.source.novel.NovelSourceAdapter

/** What [rejectNovelSourceConflicts] decided: the extensions that keep loading and the ones refused. */
internal data class NovelSourceSettlement(
    val loaded: List<Extension.Loaded>,
    val rejected: List<Extension.NotLoaded>,
)

/**
 * Refuses every extension whose novel source id another package, or a source the app registers itself, also claims.
 *
 * A novel source's numeric id is derived from its declared `info.id` alone, so two packages declaring the same one
 * would map to the same `manga.source_id`: whichever registered last would silently receive the other's library rows
 * and reading progress. That makes a duplicate id a takeover, and it is decided here, before anything is registered:
 * - a package that already owns the id in this session ([owners]) keeps it, and the newcomer is refused;
 * - with no current owner (a cold start with both installed) every claimant is refused, so the user sees the conflict
 *   instead of the app guessing which one is genuine;
 * - an id in [reserved] belongs to a source the app itself registers, and every extension claiming it is refused.
 *
 * An extension with any refused id is refused as a whole: half of an extension is not something the user chose.
 */
internal fun rejectNovelSourceConflicts(
    loaded: Collection<Extension.Loaded>,
    owners: Map<String, String>,
    reserved: Set<String>,
    novelIdsOf: (Extension.Loaded) -> Set<String> = ::declaredNovelSourceIds,
): NovelSourceSettlement {
    val idsByPackage = loaded.associate { it.pkgName to novelIdsOf(it) }
    val claimants = buildMap<String, MutableList<String>> {
        idsByPackage.forEach { (pkg, ids) -> ids.forEach { getOrPut(it) { mutableListOf() } += pkg } }
    }

    val refused = mutableMapOf<String, String>() // package -> first id it lost
    claimants.forEach { (id, packages) ->
        val losers = when {
            id in reserved -> packages
            packages.size < 2 -> emptyList()
            owners[id] in packages -> packages - owners.getValue(id)
            else -> packages
        }
        losers.forEach { refused.putIfAbsent(it, id) }
    }

    if (refused.isEmpty()) return NovelSourceSettlement(loaded.toList(), emptyList())
    val (rejected, kept) = loaded.partition { it.pkgName in refused }
    return NovelSourceSettlement(
        loaded = kept,
        rejected = rejected.map { it.refusedFor(refused.getValue(it.pkgName)) },
    )
}

internal fun declaredNovelSourceIds(extension: Extension.Loaded): Set<String> =
    extension.sources.filterIsInstance<NovelSourceAdapter>().mapTo(mutableSetOf()) { it.novelSource.info.id }

private fun Extension.Loaded.refusedFor(sourceId: String) = Extension.NotLoaded(
    name = name,
    pkgName = pkgName,
    versionName = versionName,
    versionCode = versionCode,
    isShared = isShared,
    contentWarning = contentWarning,
    signatures = signatures,
    libVersion = libVersion,
    lang = lang,
    hasUpdate = hasUpdate,
    store = store,
    reason = Extension.NotLoaded.Reason.DuplicateSource(sourceId),
)
