package eu.kanade.tachiyomi.extension.novel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class NovelExecutionEpoch {
    internal val leases = mutableMapOf<String, Any>()
}

/** Separate from legacy trust. The coordinator must never start a session unless enroll returns true. */
internal class NovelExecutionHoldStore(
    private val root: File,
    private val epoch: NovelExecutionEpoch = processEpoch,
    private val afterRename: () -> Unit = {},
) : NovelExecutionHolds {
    internal var onFaultPoint: (String) -> Unit = {}
    private data class Record(
        val op: String,
        val pkg: String,
        val version: Long,
        val signers: Set<String>,
        val hash: String,
        val reconciled: Boolean,
        val granted: Boolean,
    )

    companion object {
        private val localLock = Any()
        val processEpoch = NovelExecutionEpoch()
        private val hex = Regex("[0-9a-f]{64}")
        private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        private val dirMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        private val fileMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        private fun validPackage(pkg: String) = pkg.length <= 255 && packagePattern.matches(pkg)
        private fun validOp(op: String) = op.length in 1..128 &&
            op.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        private fun digest(text: String) = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        private fun valid(r: Record) = validPackage(r.pkg) && validOp(r.op) && r.version > 0 && hex.matches(r.hash) &&
            r.signers.size in 1..16 && r.signers.all { hex.matches(it) } && (!r.granted || r.reconciled)
        private fun attributes(path: Path): BasicFileAttributes? = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }
        private fun syncDir(dir: Path) = FileChannel.open(dir, StandardOpenOption.READ, NOFOLLOW_LINKS).use {
            it.force(true)
        }
        private const val GRANT_MAGIC = 0x53334731
        private const val KEY_BYTES = 32
    }

    private val directory get() = root.toPath().toAbsolutePath().normalize()
    private fun <T> locked(f: () -> T): T? = try {
        synchronized(localLock) {
            val dir = directory
            val parent = requireNotNull(dir.parent)
            require(attributes(parent)?.isDirectory == true)
            if (attributes(dir) == null) {
                try {
                    Files.createDirectory(dir, dirMode)
                } catch (_: java.nio.file.FileAlreadyExistsException) { }
            }
            require(attributes(dir)?.isDirectory == true)
            // Sync even for an existing directory: another process may have failed after creating it.
            syncDir(parent)
            val lockPath = dir.resolve(".lock")
            val options = setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS)
            FileChannel.open(lockPath, options, fileMode).use { channel ->
                require(attributes(lockPath)?.isRegularFile == true)
                channel.lock().use { f() }
            }
        }
    } catch (_: Exception) {
        null
    }

    /**
     * [locked] for a check that writes nothing: it neither creates the directory nor syncs its parent, which
     * [permits] would otherwise pay on every call a source makes. With no directory there is no record at all,
     * which answers [absent] exactly as a missing record does.
     */
    private fun <T> lockedRead(absent: T, f: () -> T): T? = try {
        synchronized(localLock) {
            val dir = directory
            val attrs = attributes(dir) ?: return@synchronized absent
            require(attrs.isDirectory)
            val lockPath = dir.resolve(".lock")
            val options = setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS)
            FileChannel.open(lockPath, options, fileMode).use { channel ->
                require(attributes(lockPath)?.isRegularFile == true)
                channel.lock().use { f() }
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun path(pkg: String) = directory.resolve("${digest(pkg)}.record")
    private fun pending(pkg: String) = directory.resolve("${digest(pkg)}.pending")
    private fun grantPath(pkg: String) = directory.resolve("${digest(pkg)}.grant")
    private val keyPath get() = directory.resolve("grant.key")

    /**
     * The durable execution grant for [r], bound to the package's install stamp (`lastUpdateTime`, which every
     * install, update and reinstall changes). Execution consent survives process death through this file instead of a
     * process-local lease, and only for the exact tuple it was given for: the tag is an HMAC, under a random key in
     * this app's private storage, over the operation, package, version, current signer set, artifact digest and stamp.
     * Any change to one of them, a copied or edited file, or a missing key, verifies as no grant at all.
     */
    private fun grantTag(key: ByteArray, r: Record, installedAt: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val message = listOf(
            "S39G", r.op, r.pkg, r.version.toString(), r.signers.sorted().joinToString(","), r.hash,
            installedAt.toString(),
        ).joinToString("\u0000")
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun readSmall(path: Path, max: Int): ByteArray? {
        val attrs = attributes(path) ?: return null
        require(attrs.isRegularFile && attrs.size() in 1..max.toLong())
        val buffer = ByteBuffer.allocate(max + 1)
        FileChannel.open(path, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { }
        }
        require(buffer.position() in 1..max)
        return buffer.array().copyOf(buffer.position())
    }

    private fun readKey(): ByteArray? = readSmall(keyPath, KEY_BYTES)?.also { require(it.size == KEY_BYTES) }

    /** Atomically replaces [target] with [bytes]: private temp file, fsync, no-follow checks, atomic move, dir sync. */
    private fun writeSmall(target: Path, bytes: ByteArray) {
        val temp = Files.createTempFile(directory, "s39-", ".tmp", fileMode)
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            val old = attributes(target)
            require(old == null || old.isRegularFile)
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDir(directory)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun keyForGrant(): ByteArray = readKey() ?: ByteArray(KEY_BYTES).also {
        SecureRandom().nextBytes(it)
        writeSmall(keyPath, it)
    }

    private fun writeGrant(r: Record, installedAt: Long) {
        val tag = grantTag(keyForGrant(), r, installedAt)
        val bytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(GRANT_MAGIC)
                out.writeLong(installedAt)
                out.writeUTF(tag)
            }
        }.toByteArray()
        onFaultPoint("grant")
        writeSmall(grantPath(r.pkg), bytes)
    }

    /** Removes the durable grant of [pkg], synced, so a restart cannot bring it back. */
    private fun dropGrant(pkg: String) {
        val grant = grantPath(pkg)
        val attrs = attributes(grant) ?: return
        require(attrs.isRegularFile || attrs.isSymbolicLink)
        Files.delete(grant)
        syncDir(directory)
    }

    private fun hasDurableGrant(r: Record, installedAt: Long): Boolean {
        val bytes = readSmall(grantPath(r.pkg), 256) ?: return false
        val key = readKey() ?: return false
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == GRANT_MAGIC)
            val storedAt = input.readLong()
            val tag = input.readUTF()
            require(input.available() == 0)
            storedAt == installedAt &&
                MessageDigest.isEqual(tag.toByteArray(), grantTag(key, r, installedAt).toByteArray())
        }
    }
    private fun read(pkg: String): Record? {
        // Any marker, including a symlink or malformed file, represents uncertain authority.
        require(attributes(pending(pkg)) == null)
        val p = path(pkg)
        val attrs = attributes(p) ?: return null
        require(attrs.isRegularFile && attrs.size() in 1..4096)
        val buffer = ByteBuffer.allocate(4097)
        FileChannel.open(p, StandardOpenOption.READ, NOFOLLOW_LINKS).use { channel ->
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { }
        }
        require(buffer.position() in 1..4096)
        val bytes = buffer.array().copyOf(buffer.position())
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt() == 0x53333931)
            val op = input.readUTF()
            val packageName = input.readUTF()
            val version = input.readLong()
            val hash = input.readUTF()
            val count = input.readInt()
            require(count in 1..16)
            val signers = (1..count).map { input.readUTF() }.toSet()
            require(signers.size == count)
            val state = input.readUnsignedByte()
            require(state in 0..2 && input.available() == 0)
            // A legacy serialized grant is only reconciliation, never execution authority.
            Record(op, packageName, version, signers, hash, state >= 1, false).also {
                require(valid(it) && it.pkg == pkg)
            }
        }
    }

    private fun write(r: Record) {
        require(valid(r))
        val bytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(0x53333931)
                out.writeUTF(r.op)
                out.writeUTF(r.pkg)
                out.writeLong(r.version)
                out.writeUTF(r.hash)
                out.writeInt(r.signers.size)
                r.signers.sorted().forEach(out::writeUTF)
                out.writeByte(if (r.reconciled) 1 else 0)
            }
        }.toByteArray()
        require(bytes.size <= 4096)
        val marker = pending(r.pkg)
        onFaultPoint("beforeHoldWrite")
        FileChannel.open(
            marker,
            setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS),
            fileMode,
        ).use {
            it.write(ByteBuffer.wrap(byteArrayOf(1)))
            it.force(true)
        }
        syncDir(directory)
        val temp = Files.createTempFile(directory, "s39-", ".tmp", fileMode)
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            // Never replace a symlink or an unexpected object.
            val old = attributes(path(r.pkg))
            require(old == null || old.isRegularFile)
            onFaultPoint("persist")
            Files.move(temp, path(r.pkg), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            afterRename()
            syncDir(directory)
            Files.delete(marker)
            try {
                onFaultPoint("finalSync")
                syncDir(directory)
            } catch (failure: Exception) {
                // Re-establish uncertainty if removing its marker could not be synchronized.
                onFaultPoint("restore")
                FileChannel.open(
                    marker,
                    setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS),
                    fileMode,
                ).use { it.force(true) }
                syncDir(directory)
                throw failure
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    override fun enroll(
        operationId: String,
        packageName: String,
        versionCode: Long,
        currentSigners: Set<String>,
        artifactSha256: String,
    ): Boolean {
        val candidate = Record(
            operationId,
            packageName,
            versionCode,
            currentSigners.toSet(),
            artifactSha256,
            false,
            false,
        )
        if (!valid(candidate)) return false
        return locked {
            val old = read(packageName)
            if (old == null) {
                write(candidate)
                true
            } else if (old.version < candidate.version) {
                // Monotonic update from the same publisher only: a higher version carrying a different
                // signer set is a rebind attempt and is rejected without touching the lease or the record.
                if (old.signers != candidate.signers) return@locked false
                // Monotonic update: neither the old lease nor the durable grant carries over; a fresh grant is required.
                epoch.leases.remove(path(packageName).toString())
                dropGrant(packageName)
                write(candidate)
                true
            } else {
                old.copy(reconciled = false, granted = false) == candidate
            }
        } ?: false
    }

    /** Rebind only an unreconciled DENY whose exact prior journal operation is terminal. */
    internal fun renewRejected(record: NovelInstallRecord, journal: NovelInstallJournal, installed: NovelInstalledPackages): Boolean {
        val candidate = Record(
            record.operationId, record.packageName, record.versionCode, record.currentSigners.toSet(),
            record.artifactSha256, false, false,
        )
        if (!valid(candidate) || !record.priorAbsent || !record.explicitInstallConsent ||
            record.phase != NovelInstallPhase.PREPARING
        ) return false
        return locked {
            val old = read(record.packageName) ?: return@locked false
            if (old.reconciled || old.op == candidate.op || old.copy(op = candidate.op) != candidate) return@locked false
            val prior = (journal.read(old.op) as? NovelInstallJournalRead.Found)?.record ?: return@locked false
            if (prior.operationId != old.op || prior.packageName != old.pkg || prior.versionCode != old.version ||
                prior.currentSigners != old.signers || prior.artifactSha256 != old.hash || prior.nonce == record.nonce ||
                !prior.priorAbsent || !prior.explicitInstallConsent ||
                (prior.phase != NovelInstallPhase.CANCELLED && prior.phase != NovelInstallPhase.FAILED) ||
                installed.read(record.packageName) != NovelInstalledRead.Absent
            ) return@locked false
            dropGrant(record.packageName)
            write(candidate)
            epoch.leases.remove(path(record.packageName).toString())
            true
        } ?: false
    }

    private fun matches(r: Record, op: String, facts: NovelInstalledPackageFacts) =
        r.op == op &&
            r.pkg == facts.packageName &&
            r.version == facts.longVersionCode &&
            facts.origin == NovelInstallOrigin.SHARED &&
            !facts.split &&
            facts.signers.hasCompleteCurrent &&
            r.signers == facts.signers.current

    override fun reconcile(operationId: String, installed: NovelInstalledPackageFacts): Boolean = locked {
        if (!validPackage(installed.packageName)) return@locked false
        val r = read(installed.packageName) ?: return@locked false
        if (!matches(r, operationId, installed)) return@locked false
        if (!r.reconciled) write(r.copy(reconciled = true))
        true
    } ?: false

    override fun grantExecution(
        operationId: String,
        installed: NovelInstalledPackageFacts,
        explicitConsent: Boolean,
    ): Boolean {
        if (!explicitConsent || !validPackage(installed.packageName)) return false
        return synchronized(localLock) {
            val key = path(installed.packageName).toString()
            epoch.leases.remove(key)
            val record = locked {
                val r = read(installed.packageName) ?: return@locked null
                if (!r.reconciled || !matches(r, operationId, installed)) return@locked null
                // The record itself stays DENY. The grant is a separate file written only once the record is durable,
                // so a failed record transition leaves no authority; a failed grant write is removed again.
                write(r.copy(granted = false))
                try {
                    writeGrant(r, installed.installedAt)
                } catch (failure: Exception) {
                    runCatching { dropGrant(r.pkg) }
                    throw failure
                }
                r
            } ?: return@synchronized false
            // Lock close, temporary cleanup and all filesystem I/O completed before publication.
            epoch.leases[key] = record
            true
        }
    }

    override fun permits(
        packageName: String,
        versionCode: Long,
        signers: NovelPackageSigners,
        installedAt: Long?,
    ): Boolean = permits(packageName, versionCode, signers, true, installedAt)

    /**
     * Read-only: writes nothing and syncs nothing. A package with a record runs only as the exact shared, standalone
     * tuple it was granted for, either through this process's lease or through a durable grant bound to [installedAt]
     * (the installed package's `lastUpdateTime`; null checks the lease alone).
     */
    fun permits(
        packageName: String,
        versionCode: Long,
        signers: NovelPackageSigners,
        isShared: Boolean,
        installedAt: Long? = null,
    ): Boolean = if (!validPackage(packageName)) false else lockedRead(absent = true) {
        val r = read(packageName) ?: return@lockedRead true
        val exactTuple = isShared && r.reconciled && r.version == versionCode && signers.hasCompleteCurrent &&
            r.signers == signers.current
        exactTuple && (
            epoch.leases[path(packageName).toString()] == r ||
                (installedAt != null && hasDurableGrant(r, installedAt))
            )
    } ?: false

    /**
     * The package is gone: its durable grant goes with it, so a later install of the same package, version and signers
     * needs consent again. The record stays, keeping the package managed and denied.
     */
    override fun forgetUninstalled(packageName: String): Boolean {
        if (!validPackage(packageName)) return false
        // Called for every package the system removes: most never had a grant, and need no lock or sync.
        if (runCatching { attributes(grantPath(packageName)) }.getOrNull() == null) {
            epoch.leases.remove(path(packageName).toString())
            return true
        }
        return synchronized(localLock) {
            locked {
                dropGrant(packageName)
                epoch.leases.remove(path(packageName).toString())
                true
            } ?: false
        }
    }

    override fun revokeExecution(packageName: String, versionCode: Long): Boolean {
        if (!validPackage(packageName) || versionCode <= 0) return false
        return synchronized(localLock) {
            locked {
                val r = read(packageName) ?: return@locked false
                if (r.version != versionCode) return@locked false
                // Retain the durable record and make sure it stays DENY; the durable grant goes first.
                dropGrant(packageName)
                if (r.granted) write(r.copy(granted = false))
                // Remove the process-local lease only after the durable state is DENY.
                epoch.leases.remove(path(packageName).toString())
                true
            } ?: false
        }
    }
}
