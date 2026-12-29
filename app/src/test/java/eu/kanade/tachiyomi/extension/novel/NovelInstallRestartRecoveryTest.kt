package eu.kanade.tachiyomi.extension.novel

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * S5 restart recovery: a persisted phase is evidence of past progress, never of a continuable
 * operation. Recovery may only terminate provably-safe operations retryably, keep submitted
 * operations awaiting their recorded evidence, and re-observe recorded success against fresh
 * package facts. It never resumes staging, replays a submit, relaunches a confirmation intent,
 * or grants execution.
 */
internal class NovelInstallRestartRecoveryTest {
    @TempDir lateinit var root: Path
    private val pkg = "app.novel.example"
    private val signer = "a".repeat(64)
    private val seedNonce = "d".repeat(64)

    private val metadata get() = NovelArchiveMetadata(
        pkg, 7, "v1", "1.2", listOf("$pkg.Source"), 26, setOf("app.novel.extension"), false,
        NovelPackageSigners(NovelSignerObservation.MODERN_COMPLETE, setOf(signer)),
    )

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private class MemoryJournal : NovelInstallJournal {
        var current: NovelInstallRecord? = null
        var writes = 0
        override fun insert(record: NovelInstallRecord): Boolean {
            if (current != null) return false
            current = record
            writes++
            return true
        }
        override fun read(operationId: String): NovelInstallJournalRead = current
            ?.takeIf { it.operationId == operationId }?.let(NovelInstallJournalRead::Found)
            ?: NovelInstallJournalRead.Missing
        override fun replace(expected: NovelInstallRecord, replacement: NovelInstallRecord): Boolean {
            if (current != expected) return false
            current = replacement
            writes++
            return true
        }
    }

    private class Bridge : NovelInstallSessionBridge {
        override var controlledTestActivation = true
        var permission = true
        var abandonOk = true
        var created = 0
        var submissions = 0
        var abandoned = 0
        override fun hasInstallPermission() = permission
        override fun createSession(record: NovelInstallRecord): Int {
            created++
            return 11
        }
        override fun writeSession(sessionId: Int, source: InputStream, expectedSize: Long): NovelInstallStreamReceipt {
            val bytes = source.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            return NovelInstallStreamReceipt(bytes.size.toLong(), digest)
        }
        override fun ownsSession(sessionId: Int, packageName: String) = sessionId == 11
        override fun submit(record: NovelInstallRecord): NovelInstallDispatch {
            submissions++
            return NovelInstallDispatch.SUBMITTED
        }
        override fun abandonSession(sessionId: Int): Boolean {
            abandoned++
            return abandonOk && sessionId == 11
        }
    }

    private inner class Fixture {
        val path = Files.createTempFile(Files.createTempDirectory(root, "s39-"), "artifact-", ".quarantine")
        val bytes: ByteArray
        val expected: NovelDistributionEntry
        val artifact: NovelQuarantinedArtifact
        val memory = MemoryJournal()
        val holdRoot = Files.createTempDirectory(root, "execution-").resolve("holds")
        val holds = NovelExecutionHoldStore(holdRoot.toFile())
        val bridge = Bridge()
        var installed: NovelInstalledRead = NovelInstalledRead.Absent
        var recognized = true
        private var attempts = 0
        private var nonces = 0

        init {
            ZipOutputStream(Files.newOutputStream(path)).use {
                it.putNextEntry(ZipEntry("AndroidManifest.xml"))
                it.write(NovelBinaryManifestFixture.make())
                it.closeEntry()
            }
            bytes = Files.readAllBytes(path)
            val sha = hash(bytes)
            val json = """{
              "protocol":"daimei-novel-distribution","schemaVersion":2,"repository":"fixture",
              "extensions":[{"packageName":"$pkg","longVersionCode":7,"versionName":"v1",
              "novelApi":"1.2","entryClasses":["$pkg.Source"],"minSdk":26,
              "artifact":{"url":"https://example.com/a.apk","size":${bytes.size},"sha256":"$sha"},
              "currentSigners":["$signer"]}]}"""
            expected = NovelDistributionCatalogCodec.decode(json.byteInputStream()).entries.single()
            artifact = NovelQuarantinedArtifact(
                path,
                NovelArtifactIntegrity(bytes.size.toLong(), bytes.size.toLong(), sha, sha),
            )
        }

        fun durableJournal(name: String) = NovelFileInstallJournal(root.resolve(name))

        fun coordinator(j: NovelInstallJournal = memory) = NovelInteractiveInstallCoordinator(
            NovelApkInspector(root, 30, NovelArchiveMetadataPort { metadata })::inspect,
            NovelInstalledPackages { installed },
            holds,
            j,
            bridge,
            NovelInstallRecognition { _, _ -> recognized },
            { "attempt-${++attempts}" },
            { if (++nonces == 1) "b".repeat(64) else "c".repeat(64) },
        )

        fun facts(version: Long = 7, signers: Set<String> = setOf(signer)) = NovelInstalledPackageFacts(
            pkg,
            version,
            "v1",
            NovelPackageSigners(NovelSignerObservation.MODERN_COMPLETE, signers),
        )

        fun assertHeld() = assertFalse(holds.permits(pkg, 7, metadata.signers))

        /** Durably seeds a committed operation at [phase] with the extra transition applied. */
        fun seed(
            j: NovelInstallJournal,
            phase: NovelInstallPhase = NovelInstallPhase.COMMITTING,
            extra: (NovelInstallRecord) -> NovelInstallRecord = { it },
        ): NovelInstallRecord {
            attempts = 1
            assertTrue(holds.enroll("attempt-1", pkg, 7, setOf(signer), expected.sha256))
            val base = NovelInstallRecord(
                "attempt-1", seedNonce, pkg, 7, setOf(signer), path.toString(), expected.size, expected.sha256,
            )
            assertTrue(j.insert(base))
            var record = base
            fun step(next: NovelInstallRecord) {
                val advanced = next.copy(revision = record.revision + 1)
                assertTrue(j.replace(record, advanced))
                record = advanced
            }
            step(record.copy(sessionId = 11, streamedSha256 = expected.sha256, phase = NovelInstallPhase.STAGED))
            step(record.copy(phase = NovelInstallPhase.COMMITTING, commitRequested = true))
            step(extra(record.copy(phase = phase)))
            return record
        }

        fun found(j: NovelInstallJournal): NovelInstallRecord =
            (j.read("attempt-1") as NovelInstallJournalRead.Found).record
    }

    @Test fun `restart recovery terminally cancels a staged pre-commit operation and frees one consented retry`() {
        val f = Fixture()
        val journal = f.durableJournal("staged-journal")
        assertEquals(NovelInstallPhase.STAGED, f.coordinator(journal).begin(f.artifact, f.expected, true).phase)
        f.assertHeld()
        // Process death: only durable journal and holds survive; process-local staging does not.
        val restarted = f.coordinator(journal)
        val recovered = restarted.recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.CANCELLED, recovered.phase)
        assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
        assertFalse(recovered.executionGranted)
        val record = f.found(journal)
        assertEquals(NovelInstallPhase.CANCELLED, record.phase)
        assertEquals(NovelInstallFailure.PROCESS_RESTART, record.failure)
        assertEquals(1, f.bridge.abandoned)
        f.assertHeld()
        // No stale request or session can be resumed through the pre-existing entries.
        assertEquals(recovered, restarted.resumePermission("attempt-1", true))
        assertEquals(recovered, restarted.submit("attempt-1"))
        assertEquals(0, f.bridge.submissions)
        assertEquals(NovelExecutionConsentOutcome.DENIED, restarted.authorizeExecution("attempt-1", true))
        // A fresh explicit consent is the only continuation; it still grants no execution.
        val retry = restarted.begin(f.artifact, f.expected, true)
        assertEquals(NovelInstallOutcome("attempt-2", NovelInstallPhase.STAGED), retry)
        assertFalse(retry.executionGranted)
        assertEquals(2, f.bridge.created)
        assertEquals(0, f.bridge.submissions)
        assertEquals(record, f.found(journal))
        f.assertHeld()
        assertEquals(NovelExecutionConsentOutcome.DENIED, restarted.authorizeExecution("attempt-2", true))
    }

    @Test fun `restart recovery cancels a permission-required operation without ever creating a session`() {
        val f = Fixture()
        f.bridge.permission = false
        val journal = f.durableJournal("permission-journal")
        assertEquals(
            NovelInstallPhase.PERMISSION_REQUIRED,
            f.coordinator(journal).begin(f.artifact, f.expected, true).phase,
        )
        val restarted = f.coordinator(journal)
        val recovered = restarted.recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.CANCELLED, recovered.phase)
        assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
        assertEquals(0, f.bridge.created)
        assertEquals(0, f.bridge.abandoned)
        assertEquals(NovelInstallPhase.CANCELLED, f.found(journal).phase)
        f.assertHeld()
        f.bridge.permission = true
        assertEquals(NovelInstallPhase.STAGED, restarted.begin(f.artifact, f.expected, true).phase)
        assertEquals(1, f.bridge.created)
        assertEquals(0, f.bridge.submissions)
        f.assertHeld()
    }

    @Test fun `lost native confirmation is terminated only when its session is provably abandonable`() {
        // Abandonable: no user confirmation was consumed, so ending retryably is safe.
        run {
            val f = Fixture()
            val journal = f.durableJournal("pending-ok-journal")
            f.seed(
                journal,
                NovelInstallPhase.PENDING_USER_ACTION,
            ) { it.copy(androidResult = NovelInstallCallbackStatus.PENDING_USER_ACTION) }
            val restarted = f.coordinator(journal)
            val recovered = restarted.recoverFromRestart("attempt-1")
            assertEquals(NovelInstallPhase.CANCELLED, recovered.phase)
            assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
            assertEquals(1, f.bridge.abandoned)
            assertEquals(NovelInstallPhase.CANCELLED, f.found(journal).phase)
            f.assertHeld()
            assertEquals(NovelInstallPhase.STAGED, restarted.begin(f.artifact, f.expected, true).phase)
            assertEquals(0, f.bridge.submissions)
            f.assertHeld()
        }
        // Not abandonable: a confirmation may already have been consumed; keep awaiting evidence.
        run {
            val f = Fixture()
            f.bridge.abandonOk = false
            val journal = f.durableJournal("pending-blocked-journal")
            val before = f.seed(
                journal,
                NovelInstallPhase.PENDING_USER_ACTION,
            ) { it.copy(actionPresented = true, androidResult = NovelInstallCallbackStatus.PENDING_USER_ACTION) }
            val restarted = f.coordinator(journal)
            val recovered = restarted.recoverFromRestart("attempt-1")
            assertEquals(NovelInstallPhase.RECOVERY_REQUIRED, recovered.phase)
            assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
            assertEquals(before, f.found(journal))
            assertEquals(0, f.bridge.abandoned)
            assertEquals(0, f.bridge.submissions)
            // The process-local confirmation intent is gone: it can never be relaunched, and the
            // already-presented action cannot be presented twice.
            assertEquals(
                NovelInstallOutcome("attempt-1", before.phase, before.failure),
                restarted.confirmUserAction("attempt-1", true),
            )
            assertEquals(before, f.found(journal))
            // And no second commit can be dispatched for the in-flight session.
            assertEquals(NovelInstallOutcome("attempt-1", before.phase, before.failure), restarted.submit("attempt-1"))
            assertEquals(0, f.bridge.submissions)
            assertEquals(before, f.found(journal))
            f.assertHeld()
        }
    }

    @Test fun `submitted operation without recorded evidence keeps awaiting its result across restart`() {
        for (phase in listOf(NovelInstallPhase.COMMITTING, NovelInstallPhase.RECOVERY_REQUIRED)) {
            val f = Fixture()
            val journal = f.durableJournal("awaiting-$phase-journal")
            val before = f.seed(journal, phase)
            val restarted = f.coordinator(journal)
            val recovered = restarted.recoverFromRestart("attempt-1")
            assertEquals(NovelInstallPhase.RECOVERY_REQUIRED, recovered.phase)
            assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
            assertEquals(before, f.found(journal))
            assertEquals(0, f.bridge.submissions)
            // No second commit without evidence.
            assertEquals(NovelInstallOutcome("attempt-1", phase, null), restarted.submit("attempt-1"))
            assertEquals(0, f.bridge.submissions)
            f.assertHeld()
            // Late correlated evidence still resolves the operation through the callback entry.
            f.installed = NovelInstalledRead.Present(f.facts())
            val late = restarted.onCallback(
                NovelInstallCallback("attempt-1", seedNonce, 11, NovelInstallCallbackStatus.SUCCESS),
            )
            assertEquals(NovelInstallPhase.INSTALLED_HELD, late.phase)
            assertFalse(late.executionGranted)
            f.assertHeld()
            assertEquals(NovelExecutionConsentOutcome.GRANTED, restarted.authorizeExecution("attempt-1", true))
            assertTrue(f.holds.permits(pkg, 7, metadata.signers))
        }
    }

    @Test fun `recorded success is recovered against fresh package facts and identity only`() {
        val f = Fixture()
        val journal = f.durableJournal("success-journal")
        f.seed(journal) { it.copy(androidResult = NovelInstallCallbackStatus.SUCCESS) }
        val restarted = f.coordinator(journal)
        // Fresh facts that do not match the journaled identity never become "Instalada".
        f.installed = NovelInstalledRead.Present(f.facts(version = 8))
        val mismatch = restarted.recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.RECOVERY_REQUIRED, mismatch.phase)
        assertEquals(NovelInstallFailure.INSTALLED_IDENTITY, mismatch.failure)
        f.assertHeld()
        // Recovery re-runs once real evidence exists and identity matches.
        f.installed = NovelInstalledRead.Present(f.facts())
        val held = restarted.recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.INSTALLED_HELD, held.phase)
        assertFalse(held.executionGranted)
        f.assertHeld()
        assertEquals(NovelExecutionConsentOutcome.GRANTED, restarted.authorizeExecution("attempt-1", true))
        assertTrue(f.holds.permits(pkg, 7, metadata.signers))
        // A formerly installed journal record must not substitute for a fresh Android observation.
        f.installed = NovelInstalledRead.Absent
        val removed = f.coordinator(journal).recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.RECOVERY_REQUIRED, removed.phase)
        assertEquals(NovelInstallFailure.INSTALLED_IDENTITY, removed.failure)
        assertFalse(removed.executionGranted)
        // An unrecognized install stays distinct and still DENY.
        val f2 = Fixture()
        val journal2 = f2.durableJournal("unrecognized-journal")
        f2.seed(journal2) { it.copy(androidResult = NovelInstallCallbackStatus.SUCCESS) }
        f2.recognized = false
        f2.installed = NovelInstalledRead.Present(f2.facts())
        val unrecognized = f2.coordinator(journal2).recoverFromRestart("attempt-1")
        assertEquals(NovelInstallPhase.INSTALLED_UNRECOGNIZED, unrecognized.phase)
        f2.assertHeld()
    }

    @Test fun `recorded negative android evidence ends the operation retryably without a second dispatch`() {
        for (evidence in listOf(
            NovelInstallCallbackStatus.CANCELLED to NovelInstallPhase.CANCELLED,
            NovelInstallCallbackStatus.FAILURE to NovelInstallPhase.FAILED,
        )) {
            val f = Fixture()
            val journal = f.durableJournal("negative-${evidence.first}-journal")
            f.seed(
                journal,
                NovelInstallPhase.RECOVERY_REQUIRED,
            ) { it.copy(androidResult = evidence.first, failure = NovelInstallFailure.ANDROID_FAILURE) }
            val restarted = f.coordinator(journal)
            val recovered = restarted.recoverFromRestart("attempt-1")
            assertEquals(evidence.second, recovered.phase)
            assertEquals(NovelInstallFailure.PROCESS_RESTART, recovered.failure)
            assertEquals(evidence.second, f.found(journal).phase)
            assertEquals(0, f.bridge.submissions)
            f.assertHeld()
            assertEquals(NovelInstallPhase.STAGED, restarted.begin(f.artifact, f.expected, true).phase)
            assertEquals(0, f.bridge.submissions)
            f.assertHeld()
        }
    }

    @Test fun `negative terminal journal states pass through recovery unchanged`() {
        for (phase in listOf(
            NovelInstallPhase.CANCELLED,
            NovelInstallPhase.FAILED,
            NovelInstallPhase.PRODUCTION_DISABLED,
        )) {
            val f = Fixture()
            assertTrue(f.holds.enroll("attempt-1", pkg, 7, setOf(signer), f.expected.sha256))
            f.memory.current = NovelInstallRecord(
                "attempt-1", seedNonce, pkg, 7, setOf(signer), f.path.toString(), f.expected.size, f.expected.sha256,
                sessionId = 11, streamedSha256 = f.expected.sha256, phase = phase, commitRequested = true,
                androidResult = NovelInstallCallbackStatus.SUCCESS,
                failure = NovelInstallFailure.PROCESS_RESTART,
            )
            val outcome = f.coordinator().recoverFromRestart("attempt-1")
            assertEquals(NovelInstallOutcome("attempt-1", phase, NovelInstallFailure.PROCESS_RESTART), outcome)
            assertEquals(phase, f.memory.current!!.phase)
            assertEquals(0, f.memory.writes)
            assertEquals(0, f.bridge.abandoned)
            assertEquals(0, f.bridge.submissions)
            f.assertHeld()
        }
    }

    @Test fun `recovery requires controlled activation and a journaled record`() {
        val f = Fixture()
        f.bridge.controlledTestActivation = false
        assertEquals(
            NovelInstallOutcome(
                "attempt-1",
                NovelInstallPhase.PRODUCTION_DISABLED,
                NovelInstallFailure.PRODUCTION_DISABLED,
            ),
            f.coordinator().recoverFromRestart("attempt-1"),
        )
        assertEquals(0, f.memory.writes)
        f.bridge.controlledTestActivation = true
        assertEquals(
            NovelInstallOutcome("attempt-1", NovelInstallPhase.RECOVERY_REQUIRED, NovelInstallFailure.JOURNAL),
            f.coordinator().recoverFromRestart("attempt-1"),
        )
        assertEquals(0, f.memory.writes)
        assertEquals(0, f.bridge.created)
    }

    @Test fun `runtime recovery entry fails closed without controlled activation`() {
        val context = mockk<android.content.Context>(relaxed = true)
        every { context.applicationContext } returns context
        every { context.filesDir } returns root.toFile()
        val outcome = NovelInteractiveInstallRuntime.recoverFromRestart(context, "attempt-1")
        assertEquals(
            NovelInstallOutcome(
                "attempt-1",
                NovelInstallPhase.PRODUCTION_DISABLED,
                NovelInstallFailure.PRODUCTION_DISABLED,
            ),
            outcome,
        )
        assertFalse(outcome.executionGranted)
    }
}
