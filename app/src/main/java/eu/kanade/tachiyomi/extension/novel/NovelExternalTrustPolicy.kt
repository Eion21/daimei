package eu.kanade.tachiyomi.extension.novel

/** Stable installation identity. Version and artifact digest remain bound to each individual request. */
internal data class NovelExternalIdentity(
    val repositoryUrl: String,
    val repositoryIdentity: String,
    val packageName: String,
    val currentSigners: Set<String>,
) {
    companion object {
        fun from(evidence: NovelExternalApkEvidence): NovelExternalIdentity = NovelExternalIdentity(
            evidence.repositoryUrl, evidence.repositoryIdentity, evidence.entry.packageName, evidence.currentSigners,
        )
    }
}

internal sealed interface NovelExternalInstallDecision {
    data object Review : NovelExternalInstallDecision
    data object Approved : NovelExternalInstallDecision
    data object Denied : NovelExternalInstallDecision
    data object IdentityChanged : NovelExternalInstallDecision
}

/** Read by package, not repository: moving a package to a different repository cannot reset consent. */
internal data class NovelExternalTrustRecord(val identity: NovelExternalIdentity, val allowed: Boolean)

internal fun externalInstallDecision(
    request: NovelExternalIdentity,
    record: NovelExternalTrustRecord?,
): NovelExternalInstallDecision = when {
    NovelInstallActivation.isOfficialExtensionPackage(request.packageName) -> NovelExternalInstallDecision.Denied
    record == null -> NovelExternalInstallDecision.Review
    !record.allowed -> NovelExternalInstallDecision.Denied
    record.identity != request -> NovelExternalInstallDecision.IdentityChanged
    else -> NovelExternalInstallDecision.Approved
}
