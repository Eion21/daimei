package eu.kanade.tachiyomi.extension.novel

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Collections

/** Inspected, cryptographically authenticated bytes; not consent or an installation grant. */
internal class NovelExternalApkEvidence private constructor(
    val repositoryUrl: String,
    val repositoryIdentity: String,
    val artifact: NovelQuarantinedArtifact,
    val entry: NovelDistributionEntry,
    currentSigners: Set<String>,
) {
    val currentSigners: Set<String> = Collections.unmodifiableSet(currentSigners.toSet())

    companion object {
        /** Only the configured repository's HTTPS origin may deliver this artifact. */
        fun artifactOrigin(repository: NovelExtensionRepository, entry: NovelDistributionEntry): String? {
            if (repository.official || repository.url == NovelExtensionRepositories.OFFICIAL_REPOSITORY_URL ||
                NovelInstallActivation.isOfficialExtensionPackage(entry.packageName)
            ) return null
            val catalog = repository.url.toHttpUrlOrNull() ?: return null
            val apk = entry.url.toHttpUrlOrNull() ?: return null
            if (catalog.toString() != repository.url || !catalog.isHttps || !apk.isHttps ||
                catalog.host != apk.host || catalog.port != apk.port || catalog.host.endsWith('.') ||
                catalog.username.isNotEmpty() || catalog.password.isNotEmpty() || catalog.fragment != null ||
                apk.username.isNotEmpty() || apk.password.isNotEmpty() || apk.fragment != null
            ) return null
            return catalog.newBuilder().encodedPath("/").query(null).build().toString()
        }

        fun verify(
            row: NovelExtensionCatalogEntry,
            artifact: NovelQuarantinedArtifact,
            inspector: NovelApkInspector,
            deviceSdk: Int,
        ): NovelExternalApkEvidence? {
            val repository = row.repository
            val entry = row.entry
            if (artifactOrigin(repository, entry) == null || row.catalogIdentity.isBlank()) return null
            if (inspector.inspect(artifact, entry) !is NovelInspectionResult.Observed) return null
            val signers = NovelApkSignatureVerifier.currentSigners(artifact.path, deviceSdk) ?: return null
            if (signers != entry.currentSigners) return null
            // Recheck bytes and archive identity after the verifier; the downloader stores the file in private quarantine.
            val observed = inspector.inspect(artifact, entry) as? NovelInspectionResult.Observed ?: return null
            val archive = observed.metadata.signers
            if (!archive.hasCompleteCurrent || archive.current != signers || !signers.containsAll(archive.history)) return null
            return NovelExternalApkEvidence(repository.url, row.catalogIdentity, artifact, entry, signers)
        }
    }
}
