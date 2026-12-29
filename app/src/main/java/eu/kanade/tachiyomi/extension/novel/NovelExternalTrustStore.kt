package eu.kanade.tachiyomi.extension.novel

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Persists installation consent only. Missing and unreadable records have different meanings. */
internal class NovelExternalTrustStore(private val directory: Path) {
    @Synchronized
    fun decision(identity: NovelExternalIdentity): NovelExternalInstallDecision = try {
        if (valid(identity)) externalInstallDecision(identity, read(identity.packageName)) else NovelExternalInstallDecision.Denied
    } catch (_: Exception) {
        NovelExternalInstallDecision.Denied
    }

    /** Conditional first approval: never overwrites a different binding, DENY, or corrupt record. */
    @Synchronized
    fun approve(identity: NovelExternalIdentity, explicitConsent: Boolean): Boolean {
        if (!explicitConsent) return false
        return when (decision(identity)) {
            NovelExternalInstallDecision.Approved -> true
            NovelExternalInstallDecision.Review -> write(NovelExternalTrustRecord(identity, allowed = true))
            else -> false
        }
    }

    /** Read the originally approved signer set, even when the current catalog advertises a changed signer. */
    @Synchronized
    fun approvedIdentity(row: NovelExtensionCatalogEntry): NovelExternalIdentity? = try {
        if (row.repository.official) null else read(row.entry.packageName)?.let { record ->
            record.identity.takeIf {
                record.allowed && it.repositoryUrl == row.repository.url && it.repositoryIdentity == row.catalogIdentity
            }
        }
    } catch (_: Exception) {
        null
    }

    @Synchronized
    fun revoke(identity: NovelExternalIdentity): Boolean {
        if (decision(identity) != NovelExternalInstallDecision.Approved) return false
        return write(NovelExternalTrustRecord(identity, allowed = false))
    }

    private fun slot(packageName: String): Path {
        require(packageName.matches(PACKAGE) && packageName.length <= 230)
        return directory.resolve("$packageName.trust")
    }

    private fun read(packageName: String): NovelExternalTrustRecord? {
        val path = slot(packageName)
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return null
        check(Files.isDirectory(directory, NOFOLLOW_LINKS) && directory.toRealPath() == directory)
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1..MAX_BYTES)
        return DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use { input ->
            check(input.readInt() == FORMAT)
            val allowed = when (input.readUnsignedByte()) {
                0 -> false
                1 -> true
                else -> error("Unknown trust decision")
            }
            val repo = input.readUTF()
            val repoName = input.readUTF()
            val storedPackage = input.readUTF()
            val count = input.readInt()
            check(storedPackage == packageName && count in 1..16)
            val signers = List(count) { input.readUTF() }.toSet()
            check(signers.size == count && input.read() == -1)
            val identity = NovelExternalIdentity(repo, repoName, storedPackage, signers)
            check(valid(identity))
            NovelExternalTrustRecord(identity, allowed)
        }
    }

    private fun write(record: NovelExternalTrustRecord): Boolean {
        val identity = record.identity
        if (!valid(identity)) return false
        var temporary: Path? = null
        return try {
            if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
            check(Files.isDirectory(directory, NOFOLLOW_LINKS) && directory.toRealPath() == directory)
            val temp = Files.createTempFile(directory, ".external-", ".pending")
            temporary = temp
            java.io.FileOutputStream(temp.toFile()).use { file ->
                val output = DataOutputStream(file)
                output.writeInt(FORMAT)
                output.writeByte(if (record.allowed) 1 else 0)
                output.writeUTF(identity.repositoryUrl)
                output.writeUTF(identity.repositoryIdentity)
                output.writeUTF(identity.packageName)
                output.writeInt(identity.currentSigners.size)
                identity.currentSigners.sorted().forEach(output::writeUTF)
                output.flush()
                file.fd.sync()
            }
            Files.move(temp, slot(identity.packageName), ATOMIC_MOVE, REPLACE_EXISTING)
            temporary = null
            read(identity.packageName) == record
        } catch (_: Exception) {
            false
        } finally {
            temporary?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun valid(identity: NovelExternalIdentity): Boolean =
        identity.repositoryUrl.length <= 2048 && identity.repositoryUrl.toHttpUrlOrNull()?.let {
            it.toString() == identity.repositoryUrl && it.isHttps && !it.host.endsWith('.') &&
                it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
        } == true &&
            identity.repositoryIdentity.isNotBlank() && identity.repositoryIdentity.length <= 512 &&
            identity.packageName.length <= 230 && PACKAGE.matches(identity.packageName) &&
            identity.currentSigners.size in 1..16 && identity.currentSigners.all(DIGEST::matches) &&
            !NovelInstallActivation.isOfficialExtensionPackage(identity.packageName)

    private companion object {
        const val FORMAT = 1
        const val MAX_BYTES = 12_288L
        val PACKAGE = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
        val DIGEST = Regex("[0-9a-f]{64}")
    }
}
