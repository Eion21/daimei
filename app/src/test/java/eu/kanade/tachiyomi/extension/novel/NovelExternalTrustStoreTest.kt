package eu.kanade.tachiyomi.extension.novel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class NovelExternalTrustStoreTest {
    @TempDir
    lateinit var sandbox: Path
    private val directory get() = sandbox.resolve("trust")
    private val identity = NovelExternalIdentity(
        "https://repo.example/catalog.json", "Example catalog", "app.novel.extension.example", setOf("a".repeat(64)),
    )

    @Test
    fun `approval only follows explicit consent and cannot be rebound after restart`() {
        val store = NovelExternalTrustStore(directory)
        assertFalse(store.approve(identity, explicitConsent = false))
        assertEquals(NovelExternalInstallDecision.Review, store.decision(identity))
        assertTrue(store.approve(identity, explicitConsent = true))
        val reopened = NovelExternalTrustStore(directory)
        val other = identity.copy(repositoryUrl = "https://other.example/catalog.json")
        assertEquals(NovelExternalInstallDecision.IdentityChanged, reopened.decision(other))
        assertFalse(reopened.approve(other, explicitConsent = true))
        assertEquals(NovelExternalInstallDecision.Approved, reopened.decision(identity))
    }

    @Test
    fun `revocation persists and cannot be overwritten by another approval`() {
        val store = NovelExternalTrustStore(directory)
        assertTrue(store.approve(identity, explicitConsent = true))
        assertTrue(store.revoke(identity))
        val reopened = NovelExternalTrustStore(directory)
        assertEquals(NovelExternalInstallDecision.Denied, reopened.decision(identity))
        assertFalse(reopened.approve(identity, explicitConsent = true))
    }

    @Test
    fun `unreadable record is denied and left unchanged`() {
        Files.createDirectory(directory)
        val file = directory.resolve("${identity.packageName}.trust")
        Files.writeString(file, "unreadable")
        val store = NovelExternalTrustStore(directory)
        assertEquals(NovelExternalInstallDecision.Denied, store.decision(identity))
        assertFalse(store.approve(identity, explicitConsent = true))
        assertEquals("unreadable", Files.readString(file))
    }
}
