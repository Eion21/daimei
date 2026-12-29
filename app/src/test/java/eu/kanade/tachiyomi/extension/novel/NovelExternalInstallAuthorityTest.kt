package eu.kanade.tachiyomi.extension.novel

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class NovelExternalInstallAuthorityTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun `verified consent arms only the exact artifact and a single operation of a configured repository`() {
        val context = mockk<Context>()
        every { context.filesDir } returns sandbox.toFile()
        val signer = "a".repeat(64)
        val pkg = "app.novel.extension.external"
        val entry = NovelDistributionCatalogCodec.decode(
            """{"protocol":"daimei-novel-distribution","schemaVersion":2,"repository":"Example","extensions":[
               {"packageName":"$pkg","longVersionCode":2,"versionName":"2","novelApi":"1.1",
                "entryClasses":["$pkg.Source"],"minSdk":26,
                "artifact":{"url":"https://repo.example/app.apk","size":1,"sha256":"$signer"},
                "currentSigners":["$signer"]}]}""".byteInputStream(),
        ).entries.single()
        val path = sandbox.resolve("artifact.quarantine")
        val artifact = mockk<NovelQuarantinedArtifact>()
        every { artifact.path } returns path
        val proof = mockk<NovelExternalApkEvidence>()
        every { proof.entry } returns entry
        every { proof.artifact } returns artifact
        every { proof.repositoryUrl } returns "https://repo.example/catalog.json"
        every { proof.repositoryIdentity } returns "Example"
        every { proof.currentSigners } returns setOf(signer)
        val record = NovelInstallRecord("one", "b".repeat(64), pkg, 2, setOf(signer), path.toString(), 1, signer)
        var configured = true

        try {
            assertFalse(NovelExternalInstallAuthority.arm(context, proof, approveSigner = false) { configured })
            assertFalse(NovelExternalInstallAuthority.permits(context, record))
            assertTrue(NovelExternalInstallAuthority.arm(context, proof, approveSigner = true) { configured })
            assertFalse(NovelExternalInstallAuthority.permits(context, record.copy(artifactSha256 = "c".repeat(64))))
            assertFalse(NovelExternalInstallAuthority.permits(context, record.copy(versionCode = 3)))
            assertTrue(NovelExternalInstallAuthority.permits(context, record))
            assertTrue(NovelExternalInstallAuthority.permits(context, record.copy(commitRequested = true)))
            assertFalse(NovelExternalInstallAuthority.permits(context, record.copy(operationId = "two")))
            configured = false
            assertFalse(NovelExternalInstallAuthority.permits(context, record))
            configured = true
            val repository = NovelExtensionRepository("https://repo.example/catalog.json", official = false)
            val row = NovelExtensionCatalogEntry(repository, entry, "Example")
            assertFalse(NovelExternalInstallAuthority.revoke(context, row.copy(catalogIdentity = "Other")))
            assertTrue(NovelExternalInstallAuthority.permits(context, record))
            assertTrue(NovelExternalInstallAuthority.revoke(context, row))
            assertFalse(NovelExternalInstallAuthority.permits(context, record))
            NovelExternalInstallAuthority.clear(proof)
            assertFalse(NovelExternalInstallAuthority.arm(context, proof, approveSigner = true) { configured })
        } finally {
            NovelExternalInstallAuthority.clear(proof)
        }
        assertFalse(NovelExternalInstallAuthority.permits(context, record))
    }
}
