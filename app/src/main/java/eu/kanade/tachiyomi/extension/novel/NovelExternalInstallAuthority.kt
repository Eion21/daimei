package eu.kanade.tachiyomi.extension.novel

import android.content.Context
import java.nio.file.Path

/** External installation authorization is process-local and tied to one verified artifact and operation. */
internal object NovelExternalInstallAuthority {
    private data class Pending(
        val proof: NovelExternalApkEvidence,
        val stillConfigured: () -> Boolean,
        val operationId: String? = null,
    )

    private var pending: Pending? = null
    private var storeRoot: Path? = null
    private var store: NovelExternalTrustStore? = null

    private fun trust(context: Context): NovelExternalTrustStore {
        val root = context.filesDir.canonicalFile.resolve("external-install-trust").toPath()
        if (storeRoot != root) {
            store = NovelExternalTrustStore(root)
            storeRoot = root
            pending = null
        }
        return requireNotNull(store)
    }

    @Synchronized
    fun decision(context: Context, proof: NovelExternalApkEvidence): NovelExternalInstallDecision =
        trust(context).decision(NovelExternalIdentity.from(proof))

    @Synchronized
    fun hasApproval(context: Context, row: NovelExtensionCatalogEntry): Boolean =
        trust(context).approvedIdentity(row) != null

    @Synchronized
    fun revoke(context: Context, row: NovelExtensionCatalogEntry): Boolean {
        val trust = trust(context)
        val identity = trust.approvedIdentity(row) ?: return false
        if (!trust.revoke(identity)) return false
        if (pending?.proof?.let(NovelExternalIdentity::from) == identity) pending = null
        return true
    }

    @Synchronized
    fun arm(
        context: Context,
        proof: NovelExternalApkEvidence,
        approveSigner: Boolean,
        stillConfigured: () -> Boolean,
    ): Boolean {
        val trust = trust(context)
        if (pending != null || !stillConfigured()) return false
        val identity = NovelExternalIdentity.from(proof)
        val approved = trust.decision(identity) == NovelExternalInstallDecision.Approved ||
            (approveSigner && trust.approve(identity, explicitConsent = true))
        if (!approved) return false
        pending = Pending(proof, stillConfigured)
        return true
    }

    /** Consumed only by the Android bridge after the host gate, at session creation and commit. */
    @Synchronized
    fun permits(context: Context, record: NovelInstallRecord): Boolean {
        val trust = trust(context)
        val candidate = pending ?: return false
        val proof = candidate.proof
        val entry = proof.entry
        if (!record.priorAbsent || !record.explicitInstallConsent ||
            record.packageName != entry.packageName || record.versionCode != entry.longVersionCode ||
            record.currentSigners != proof.currentSigners || record.artifactPath != proof.artifact.path.toString() ||
            record.artifactSha256 != entry.sha256 || record.artifactSize != entry.size ||
            (candidate.operationId != null && candidate.operationId != record.operationId) || !candidate.stillConfigured() ||
            trust.decision(NovelExternalIdentity.from(proof)) != NovelExternalInstallDecision.Approved
        ) return false
        pending = candidate.copy(operationId = record.operationId)
        return true
    }

    @Synchronized
    fun clear(proof: NovelExternalApkEvidence) {
        if (pending?.proof === proof) pending = null
    }
}
