package eu.kanade.tachiyomi.extension.novel

import com.android.apksig.ApkVerifier
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** Authentication of APK bytes only. Does not grant any install or execution authority. */
internal object NovelApkSignatureVerifier {
    fun currentSigners(path: Path, deviceSdk: Int): Set<String>? {
        if (deviceSdk < 28 || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return try {
            val result = ApkVerifier.Builder(path.toFile())
                .setMinCheckedPlatformVersion(deviceSdk)
                .setMaxCheckedPlatformVersion(deviceSdk)
                .build()
                .verify()
            if (!result.isVerified || !(result.isVerifiedUsingV2Scheme || result.isVerifiedUsingV3Scheme)) return null
            val certificates = result.signerCertificates
            if (certificates.size !in 1..16) return null
            val sha256 = MessageDigest.getInstance("SHA-256")
            certificates.map { certificate ->
                sha256.digest(certificate.encoded).joinToString("") { "%02x".format(it) }
            }.toSet().takeIf { it.size == certificates.size }
        } catch (_: Exception) {
            null
        }
    }
}
