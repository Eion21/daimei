package eu.kanade.tachiyomi.extension.novel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelExternalTrustPolicyTest {
    private val identity = NovelExternalIdentity(
        "https://catalog.example/catalog.json", "Example repository", "app.novel.extension.example",
        setOf("a".repeat(64), "b".repeat(64)),
    )

    @Test
    fun `unknown identity needs review and exact approved identity is reusable`() {
        assertEquals(NovelExternalInstallDecision.Review, externalInstallDecision(identity, null))
        val record = NovelExternalTrustRecord(identity, allowed = true)
        assertEquals(NovelExternalInstallDecision.Approved, externalInstallDecision(identity, record))
        assertEquals(
            NovelExternalInstallDecision.Approved,
            externalInstallDecision(identity.copy(currentSigners = identity.currentSigners.reversed().toSet()), record),
        )
    }

    @Test
    fun `repository identity and complete signer set cannot change silently`() {
        val record = NovelExternalTrustRecord(identity, allowed = true)
        listOf(
            identity.copy(repositoryUrl = "https://other.example/catalog.json"),
            identity.copy(repositoryIdentity = "Different repository"),
            identity.copy(currentSigners = setOf(identity.currentSigners.first())),
            identity.copy(currentSigners = identity.currentSigners + "c".repeat(64)),
        ).forEach { assertEquals(NovelExternalInstallDecision.IdentityChanged, externalInstallDecision(it, record)) }
    }

    @Test
    fun `official identity and persistent denial cannot inherit installation consent`() {
        val denied = NovelExternalTrustRecord(identity, allowed = false)
        assertEquals(NovelExternalInstallDecision.Denied, externalInstallDecision(identity, denied))
        val official = identity.copy(packageName = "app.novel.extension.matchanovels")
        assertEquals(
            NovelExternalInstallDecision.Denied,
            externalInstallDecision(official, NovelExternalTrustRecord(official, allowed = true)),
        )
    }
}
