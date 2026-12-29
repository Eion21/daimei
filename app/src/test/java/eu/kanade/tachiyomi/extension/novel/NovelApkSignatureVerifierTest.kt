package eu.kanade.tachiyomi.extension.novel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NovelApkSignatureVerifierTest {
    @TempDir
    lateinit var temp: Path

    private val signed: Path get() = Path.of(requireNotNull(System.getProperty("daimei.signatureFixture")))

    @Test
    fun `a real signed standalone APK yields its authenticated signer set`() {
        val signers = NovelApkSignatureVerifier.currentSigners(signed, 35)
        assertNotNull(signers)
        assertEquals(1, signers?.size)
        assertEquals(true, signers?.single()?.matches(Regex("[a-f0-9]{64}")))
    }

    @Test
    fun `repacking unsigned APK content does not yield a signer set`() {
        val unsigned = temp.resolve("unsigned.apk")
        ZipOutputStream(Files.newOutputStream(unsigned)).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(0, 1, 2, 3))
            zip.closeEntry()
        }
        assertNull(NovelApkSignatureVerifier.currentSigners(unsigned, 35))
    }

    @Test
    fun `the external verifier is unavailable below the complete signer API`() {
        assertNull(NovelApkSignatureVerifier.currentSigners(signed, 27))
    }
}
