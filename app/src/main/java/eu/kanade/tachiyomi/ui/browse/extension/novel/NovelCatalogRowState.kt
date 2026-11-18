package eu.kanade.tachiyomi.ui.browse.extension.novel

import eu.kanade.tachiyomi.extension.novel.NovelDistributionEntry
import eu.kanade.tachiyomi.extension.novel.NovelInstallOrigin
import eu.kanade.tachiyomi.extension.novel.NovelInstalledRead

internal enum class NovelCatalogRowState { AVAILABLE, INSTALLED, UPDATE, BLOCKED }

/** Presentation only. The coordinator independently validates the actual request again. */
internal fun catalogRowState(entry: NovelDistributionEntry, observed: NovelInstalledRead?): NovelCatalogRowState =
    when (observed) {
        NovelInstalledRead.Absent -> NovelCatalogRowState.AVAILABLE
        is NovelInstalledRead.Present -> {
            val facts = observed.facts
            val signers = facts.signers
            when {
                facts.packageName != entry.packageName || facts.longVersionCode <= 0 ||
                    facts.origin != NovelInstallOrigin.SHARED || facts.split || !signers.hasCompleteCurrent ||
                    signers.current != entry.currentSigners || !signers.current.containsAll(signers.history) ->
                    NovelCatalogRowState.BLOCKED
                facts.longVersionCode < entry.longVersionCode -> NovelCatalogRowState.UPDATE
                else -> NovelCatalogRowState.INSTALLED
            }
        }
        else -> NovelCatalogRowState.BLOCKED
    }
