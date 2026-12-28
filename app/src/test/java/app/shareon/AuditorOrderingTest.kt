package app.shareon

import android.app.Application
import android.content.Context
import android.content.RestrictionsManager
import android.os.Bundle
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditCodec
import app.shareon.core.audit.AuditEvent
import app.shareon.core.audit.AuditFormat
import app.shareon.core.audit.AuditLog
import app.shareon.core.audit.AuditLog.DiscardCause
import app.shareon.core.audit.AuditOutcome
import app.shareon.core.audit.AuditSender
import app.shareon.core.audit.AuditSettings
import app.shareon.core.audit.senderFor
import app.shareon.data.AuditQueueProvenance
import app.shareon.data.Auditor
import app.shareon.data.ManagedConfigSource
import app.shareon.data.mdmFeedbackExecutor
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import androidx.enterprise.feedback.KeyedAppState
import androidx.enterprise.feedback.RecordingKeyedAppStatesReporter
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import app.shareon.data.AuditReconciliationWorker
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuditorOrderingTest {
    @Test fun failedManagedFeedbackDoesNotEscapeFromTheBackgroundTask() {
        val queue = ArrayDeque<Runnable>()
        val executor = mdmFeedbackExecutor(Executor { queue.addLast(it) })
        var delivered = false
        executor.execute { throw SecurityException("binding denied") }
        executor.execute { throw IllegalStateException("binding failed") }
        executor.execute { delivered = true }

        queue.removeFirst().run()
        queue.removeFirst().run()
        queue.removeFirst().run()

        assertTrue(delivered)
    }

    private class SerialQueue : AbstractExecutorService() {
        private val pending = ArrayDeque<Runnable>()
        private var stopped = false
        override fun execute(command: Runnable) { check(!stopped); pending.addLast(command) }
        fun drain() {
            var executed = 0
            while (pending.isNotEmpty()) { check(++executed < 1000); pending.removeFirst().run() }
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> = pending.toMutableList().also { pending.clear(); stopped = true }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && pending.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private class Fixture(sender: (AuditSettings) -> AuditSender = ::senderFor) {
        // Attach a synthetic application without onCreate: no background config collector can race this queue.
        val app = ShareonApp().also {
            ReflectionHelpers.callInstanceMethod<Void>(it, "attachBaseContext",
                ReflectionHelpers.ClassParameter.from(Context::class.java, ApplicationProvider.getApplicationContext<Application>()))
        }
        val source = ManagedConfigSource(app)
        val queue = SerialQueue()
        val auditor: Auditor
        init {
            ReflectionHelpers.setField(app, "config", source)
            auditor = Auditor(app, queue, sender)
        }
        fun config(
            version: String = "one", user: String = "fixture-user", includePaths: Boolean = true,
            endpoint: String = "https://siem.invalid/events", token: String? = null, format: String? = null, email: String? = null,
        ): app.shareon.core.ManagedState {
            val rm = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
            shadowOf(rm).setApplicationRestrictions(Bundle().apply {
                putString("audit_endpoint", endpoint)
                putString("config_version", version)
                putString("user_name", user)
                putBoolean("audit_include_paths", includePaths)
                token?.let { putString("audit_token", it) }
                format?.let { putString("audit_format", it) }
                email?.let { putString("user_email", it) }
            })
            app.config.reload()
            return app.config.state.value
        }
        fun turnOff(): app.shareon.core.ManagedState {
            val rm = app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
            shadowOf(rm).setApplicationRestrictions(Bundle())
            app.config.reload()
            return app.config.state.value
        }
    }

    private class ColdStart(
        app: ShareonApp,
        enqueueWork: ((String, OneTimeWorkRequest) -> Unit)? = null,
        senderFactory: (AuditSettings) -> AuditSender = { error("Unexpected delivery") },
    ) {
        private val restrictions = Shadow.extract<FailingManagedRestrictionsShadow>(
            app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager,
        )
        val source = ManagedConfigSource(app.also { restrictions.failRead = true })
        val queue = SerialQueue()
        val auditor: Auditor

        init {
            ReflectionHelpers.setField(app, "config", source)
            auditor = if (enqueueWork == null) Auditor(app, queue, senderFactory)
                else Auditor(app, queue, senderFactory, enqueueWork)
        }

        fun allowReading() {
            restrictions.failRead = false
        }

        fun recover() {
            allowReading()
            source.reload()
        }

        fun disableAudit() {
            restrictions.setApplicationRestrictions(Bundle.EMPTY)
            recover()
        }
    }

    private class Delivery {
        val settings = mutableListOf<AuditSettings>()
        val events = mutableListOf<AuditEvent>()
        private val batches = mutableMapOf<String, MutableList<String>>()
        var failNext = false
        fun sender(policy: AuditSettings): AuditSender {
            settings += policy
            return AuditSender { batch ->
                if (failNext) {
                    failNext = false
                    throw IOException("Synthetic receiver unavailable")
                }
                batches.getOrPut(policy.host, ::mutableListOf).add(batch.joinToString("\n") { AuditCodec.toJson(it).toString() })
                events += batch
            }
        }
        fun payloads(host: String) = batches[host].orEmpty().joinToString("\n")
    }

    private fun readableRestart(app: ShareonApp, delivery: Delivery): Auditor {
        ReflectionHelpers.setField(app, "config", ManagedConfigSource(app))
        return Auditor(app, java.util.concurrent.Executor { it.run() }, delivery::sender)
    }

    private fun auditFile(app: ShareonApp, name: String) = File(app.noBackupFilesDir, "audit/$name")

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun heldQueueVerifiesEvenWhenTheNextProcessStartsReadable() {
        for (sameRecipient in listOf(true, false)) {
            val f = Fixture()
            f.auditor.onConfig(f.turnOff())
            f.queue.drain()
            f.config()
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "fixture/old.txt")
            f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
            f.queue.drain()
            val original = f.auditor.log.peek(10)

            val first = Delivery()
            val unreadable = ColdStart(f.app, senderFactory = first::sender)
            assertEquals(0, unreadable.auditor.flushNow().sent)
            assertTrue(first.settings.isEmpty())
            if (!sameRecipient) f.config(endpoint = "https://other.invalid/events")
            unreadable.allowReading() // No successful read or recovery happened in the first process.

            val second = Delivery()
            val readable = readableRestart(f.app, second)
            readable.flushNow()

            if (sameRecipient) {
                assertEquals(original, second.events)
            } else {
                assertTrue(second.events.none { it in original })
                assertEquals(AuditAction.CONFIG_APPLIED, second.events.single().action)
                assertTrue(second.events.single().detail.contains("discarded_pending=3"))
            }
            assertFalse(auditFile(f.app, "queue.recovery").exists())
        }
    }

    @Test fun ordinaryReadableStartupDiscardsLegacyEventsWithUnknownProvenance() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)
        auditFile(f.app, "queue.jsonl").writeText(original.joinToString("\n") { AuditCodec.toJson(it).toString() })
        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertTrue(delivery.events.isEmpty())
        assertEquals(original.size.toLong(), restarted.status.value.dropped)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun unreadableRecoveryJournalBlocksDeliveryUntilItCanBePersisted() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)
        val journal = auditFile(f.app, "queue.recovery")
        assertTrue(journal.mkdir())
        val delivery = Delivery()
        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        f.config(endpoint = "https://other.invalid/events")
        startup.recover()

        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(delivery.settings.isEmpty())
        assertEquals(original, startup.auditor.log.peek(10))

        assertTrue(journal.delete())
        assertEquals(1, startup.auditor.flushNow().sent)
        assertTrue(delivery.events.single().detail.contains("discarded_pending=2"))
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun backupHoldSurvivesProcessExitWhenThePrimaryFileCannotBeWritten() {
        for (sameRecipient in listOf(true, false)) {
            val f = Fixture()
            f.auditor.onConfig(f.turnOff())
            f.queue.drain()
            f.config()
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
            f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
            f.queue.drain()
            val original = f.auditor.log.peek(10)
            val primary = auditFile(f.app, "queue.recovery")
            val backup = File(f.app.noBackupFilesDir, "audit-recovery.hold")
            assertTrue(primary.mkdir())
            val first = Delivery()
            val startup = ColdStart(f.app, senderFactory = first::sender)
            assertTrue(backup.isFile)
            assertEquals(0, startup.auditor.flushNow().sent)
            assertTrue(first.settings.isEmpty())
            if (!sameRecipient) f.config(endpoint = "https://other.invalid/events")
            assertTrue(primary.delete())
            startup.allowReading()

            val second = Delivery()
            readableRestart(f.app, second).flushNow()
            if (sameRecipient) {
                assertEquals(original, second.events)
                assertEquals(3, second.events.size)
            } else {
                assertTrue(second.events.none { it in original })
                assertTrue(second.events.single().detail.contains("discarded_pending=3"))
            }
            assertFalse(backup.exists())
        }
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun failureOfBothHoldWritesBlocksTheProcessButCannotLeaveEvidenceAfterRestart() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)
        val primary = auditFile(f.app, "queue.recovery")
        val backup = File(f.app.noBackupFilesDir, "audit-recovery.hold")
        assertTrue(primary.mkdir())
        assertTrue(backup.mkdir())
        val first = Delivery()
        val startup = ColdStart(f.app, senderFactory = first::sender)
        f.config(endpoint = "https://other.invalid/events")
        startup.recover()

        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(first.settings.isEmpty())
        assertEquals(original, startup.auditor.log.peek(10))

        assertTrue(primary.delete())
        assertTrue(backup.delete())
        val second = Delivery()
        // Even without a durable ADR-48 hold, an ordinary startup verifies the current recipient.
        val restarted = readableRestart(f.app, second)
        assertEquals(0, restarted.flushNow().sent)
        assertTrue(second.events.isEmpty())
        assertEquals(original.size.toLong(), restarted.status.value.dropped)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun verifiedQueueIsStillHeldIfTheRecipientChangesBeforeFirstDelivery() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)
        val delivery = Delivery()
        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        startup.recover()
        startup.auditor.onConfig(startup.source.state.value)
        startup.queue.drain()
        assertEquals(original, startup.auditor.log.peek(10))
        assertTrue(auditFile(f.app, "queue.recovery").exists())

        f.config(endpoint = "https://other.invalid/events")
        assertEquals(1, startup.auditor.flushNow().sent)
        assertTrue(delivery.events.single().detail.contains("discarded_pending=2"))
        assertFalse(auditFile(f.app, "queue.recovery").exists())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun heldFlushVerifiesTheSelectedBatchAfterADelayedWriter() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val delivered = Delivery()
        var delayFirst = true
        lateinit var startup: ColdStart
        startup = ColdStart(f.app) { settings ->
            if (delayFirst) {
                delayFirst = false
                // Sender preparation runs after whole-queue verification but before the shipper selects its batch.
                f.config(user = "qa-identity-b", endpoint = "https://other.invalid/events")
                startup.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, path = "fixture/queued-b.txt")
                f.config()
                startup.queue.drain()
                assertTrue(startup.auditor.log.peek(10).none { it.identity.user == "qa-identity-b" })
            }
            delivered.sender(settings)
        }
        startup.recover()

        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(delivered.events.isEmpty())

        assertEquals(1, startup.auditor.flushNow().sent)
        assertEquals(AuditAction.CONFIG_APPLIED, delivered.events.single().action)
        assertEquals("fixture-user", delivered.events.single().identity.user)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun repeatedSlashesIdentifyADifferentRawEndpointPath() {
        val f = Fixture()
        f.config(endpoint = "https://siem.invalid/team//events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)

        val delivery = Delivery()
        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        f.config(endpoint = "https://siem.invalid/team/events")
        startup.recover()

        assertEquals(1, startup.auditor.flushNow().sent)
        assertTrue(delivery.events.none { it in original })
        assertTrue(delivery.events.single().detail.contains("discarded_pending=2"))
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun discardIsReportedOnceAcrossCleanupFailureAndRestartAfterWritingTheReport() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        // Preserve the discard header across a failed atomic queue rewrite.
        f.auditor.log.reconcile(DiscardCause.UNVERIFIED, unwritten = 1) { it }
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        val before = Delivery()
        val startup = ColdStart(f.app, senderFactory = before::sender)
        f.config(endpoint = "https://other.invalid/events")
        startup.recover()

        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(before.settings.isEmpty())
        val journal = auditFile(f.app, "queue.recovery")
        val intent = journal.readText()
        assertTrue(intent.startsWith("2 "))
        assertEquals(2, startup.auditor.log.size())
        assertTrue(blockedRewrite.delete())

        val after = Delivery()
        val retry = readableRestart(f.app, after)
        retry.onConfig(f.app.config.state.value)
        val report = retry.log.peek(10).single()
        assertTrue(report.detail.contains("discarded_pending=2"))
        journal.writeText(intent) // Simulate an interruption after the report is durable but the journal is still present.

        val restarted = readableRestart(f.app, after)
        assertEquals(1, restarted.flushNow().sent)
        assertEquals(listOf(report), after.events)
        assertFalse(journal.exists())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun disablingAfterRecoveryCountWriteFailsKeepsTheOriginalDiscardCause() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        repeat(2) { f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS) }
        f.queue.drain()
        assertEquals(3, f.auditor.log.size())

        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        f.config(endpoint = "https://b.invalid/events")
        startup.recover()
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        assertTrue(startup.auditor.flushNow().error != null)
        assertEquals(0, startup.auditor.log.size())
        assertTrue(delivery.settings.isEmpty())
        val journal = auditFile(f.app, "queue.recovery")
        val pendingRecovery = journal.readText()
        assertTrue(pendingRecovery.startsWith("3 "))

        startup.disableAudit()
        assertTrue(startup.auditor.flushNow().error != null)
        assertEquals(pendingRecovery, journal.readText())
        assertTrue(delivery.settings.isEmpty())
        assertTrue(blockedRewrite.delete())
        assertTrue(startup.auditor.reconcileNow())
        assertFalse(journal.exists())
        assertEquals(mapOf(DiscardCause.UNVERIFIED to 3L), startup.auditor.status.value.discards)

        // Replay the same recovery after its count was written, before the journal could be removed.
        journal.writeText(pendingRecovery)
        repeat(2) {
            val restarted = readableRestart(f.app, delivery)
            assertEquals(0, restarted.flushNow().sent)
            assertEquals(mapOf(DiscardCause.UNVERIFIED to 3L), restarted.status.value.discards)
            assertFalse(journal.exists())
        }
        assertTrue(delivery.settings.isEmpty())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun disablingAfterFailedRecoveryPurgeCountsOnlyTheRemainingRows() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val startup = failedRecoveryPurge(f, delivery)
        val journal = auditFile(f.app, "queue.recovery")
        val pending = journal.readText()

        startup.disableAudit()
        assertTrue(startup.auditor.reconcileNow())
        assertEquals(0, startup.auditor.log.size())
        assertEquals(mapOf(DiscardCause.AUDIT_DISABLED to 3L), startup.auditor.status.value.discards)
        assertFalse(journal.exists())
        assertDisabledRecoveryRemainsCountedOnce(f, delivery, pending)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun readableDisabledRestartCountsOnlyTheRowsLeftByFailedRecoveryPurge() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        failedRecoveryPurge(f, delivery)
        val journal = auditFile(f.app, "queue.recovery")
        val pending = journal.readText()
        // The policy changes while the previous process is stopped.
        val manager = f.app.getSystemService(RestrictionsManager::class.java)
        shadowOf(manager).setApplicationRestrictions(Bundle.EMPTY)
        assertDisabledRecoveryRemainsCountedOnce(f, delivery, pending)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun disablingWithAnUnappliedPrivacyTransitionCountsPendingPurgeOnce() {
        assertDisabledWithPendingPrivacyTransition(restartBeforeRetry = false)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun restartingDisabledWithAnUnappliedPrivacyTransitionCountsPendingPurgeOnce() {
        assertDisabledWithPendingPrivacyTransition(restartBeforeRetry = true)
    }

    private fun assertDisabledWithPendingPrivacyTransition(restartBeforeRetry: Boolean) {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val startup = failedRecoveryPurge(f, delivery)
        val originalRows = startup.auditor.log.peek(10)
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        val privacyPolicy = try {
            assertTrue(blockedRewrite.mkdir())
            val policy = f.config("restricted", endpoint = "https://b.invalid/events", includePaths = false)
            assertEquals(originalRows, startup.auditor.log.peek(10))
            f.turnOff()
            assertEquals(originalRows, startup.auditor.log.peek(10))
            // Both policy changes must survive a failed rewrite so the retry sees them in order.
            val transitions = File(f.app.noBackupFilesDir, "audit-transitions").readLines().drop(1)
            assertEquals(listOf("unverified", "audit_disabled"), transitions.map { it.split(' ')[1] })
            policy
        } finally {
            blockedRewrite.delete()
        }

        fun assertReconciled(auditor: Auditor) {
            assertEquals(0, auditor.flushNow().sent)
            assertEquals(0, auditor.log.size())
            val status = auditor.status.value
            assertEquals(3L, status.discards.values.sum())
            assertEquals(3L, status.dropped)
            val report = auditor.mdmStates(privacyPolicy, status).single { it.key == "audit_delivery" }
            assertTrue(report.data.orEmpty().split(';').contains("dropped=3"))
            assertFalse(auditFile(f.app, "queue.recovery").exists())
        }

        val firstRetry = if (restartBeforeRetry) readableRestart(f.app, delivery) else startup.auditor
        assertReconciled(firstRetry)
        assertReconciled(readableRestart(f.app, delivery))
        assertTrue(delivery.settings.isEmpty())
        assertTrue(delivery.events.isEmpty())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun replacingRecipientAfterFailedRecoveryPurgeCountsOnlyTheRemainingRows() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val startup = failedRecoveryPurge(f, delivery)
        val originalIds = startup.auditor.log.peek(10).map { it.id }.toSet()

        f.config(endpoint = "https://c.invalid/events")
        assertEquals(1, startup.auditor.flushNow().sent)
        assertEquals(mapOf(DiscardCause.RECIPIENT_CHANGED to 3L), startup.auditor.status.value.discards)
        assertEquals(listOf("c.invalid"), delivery.settings.map { it.host })
        assertEquals(AuditAction.CONFIG_APPLIED, delivery.events.single().action)
        assertTrue(delivery.events.none { it.id in originalIds })
        assertTrue(delivery.events.single().detail.contains("discarded_pending=3"))
        assertFalse(auditFile(f.app, "queue.recovery").exists())

        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(mapOf(DiscardCause.RECIPIENT_CHANGED to 3L), restarted.status.value.discards)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun tighteningPrivacyDiscardsAnEntireMixedHeldQueue() {
        assertPrivacyTransitionRecovery(rows = 2, unsignedRows = 1, pendingPurge = false)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun tighteningPrivacyCountsAPendingPurgeWithSignedRowsOnce() {
        assertPrivacyTransitionRecovery(rows = 3, unsignedRows = 0, pendingPurge = true)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun tighteningPrivacyCountsAMixedPendingPurgeOnce() {
        assertPrivacyTransitionRecovery(rows = 3, unsignedRows = 1, pendingPurge = true)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun tighteningPrivacyCountsAPendingPurgeWithUnsignedRowsOnce() {
        assertPrivacyTransitionRecovery(rows = 3, unsignedRows = 3, pendingPurge = true)
    }

    private fun assertPrivacyTransitionRecovery(rows: Int, unsignedRows: Int, pendingPurge: Boolean) {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config()
        repeat(rows - 1) {
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "fixture/document.txt")
        }
        f.queue.drain()
        val originalIds = f.auditor.log.peek(rows).map { it.id }.toSet()
        assertEquals(rows, originalIds.size)
        val queue = auditFile(f.app, "queue.jsonl")
        val stored = queue.readLines().filter { it.isNotBlank() }
        val unsigned = stored.takeLast(unsignedRows).map {
            JSONObject(it).apply { remove("_queue_proof") }.toString()
        }
        queue.writeText((stored.dropLast(unsignedRows) + unsigned).joinToString("\n", postfix = "\n"))
        val journal = auditFile(f.app, "queue.recovery")
        if (pendingPurge) journal.writeText("$rows fixture-recovery\n")
        val coldStart = ColdStart(f.app, senderFactory = delivery::sender)
        assertEquals(0, coldStart.auditor.flushNow().sent)
        coldStart.recover()

        f.config("restricted", includePaths = false)
        assertEquals(1, coldStart.auditor.flushNow().sent)
        assertEquals(AuditAction.CONFIG_APPLIED, delivery.events.single().action)
        assertTrue(delivery.events.single().id !in originalIds)
        assertTrue(delivery.events.single().detail.contains("discarded_pending=$rows"))
        val expected = mapOf(DiscardCause.UNVERIFIED to rows.toLong())
        assertEquals(expected, coldStart.auditor.status.value.discards)
        assertFalse(journal.exists())

        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(expected, restarted.status.value.discards)
    }

    private fun failedRecoveryPurge(f: Fixture, delivery: Delivery): ColdStart {
        f.config(endpoint = "https://a.invalid/events")
        repeat(2) { f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS) }
        f.queue.drain()
        // The existing header makes recovery purge rewrite the file instead of unlinking it.
        f.auditor.log.reconcile(DiscardCause.UNVERIFIED, operationId = "fixture-header") { it }
        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        f.config(endpoint = "https://b.invalid/events")
        startup.recover()
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        assertTrue(startup.auditor.flushNow().error != null)
        assertEquals(3, startup.auditor.log.size())
        assertTrue(auditFile(f.app, "queue.recovery").readText().startsWith("3 "))
        assertTrue(delivery.settings.isEmpty())
        assertTrue(blockedRewrite.delete())
        return startup
    }

    private fun assertDisabledRecoveryRemainsCountedOnce(f: Fixture, delivery: Delivery, pending: String) {
        val journal = auditFile(f.app, "queue.recovery")
        repeat(2) {
            journal.writeText(pending)
            val restarted = readableRestart(f.app, delivery)
            assertEquals(0, restarted.flushNow().sent)
            assertEquals(0, restarted.log.size())
            assertEquals(mapOf(DiscardCause.AUDIT_DISABLED to 3L), restarted.status.value.discards)
            assertFalse(journal.exists())
        }
        assertTrue(delivery.settings.isEmpty())
        assertTrue(delivery.events.isEmpty())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun restartedDiscardReportUsesTheNewRecipientsIdentityAndConfigVersion() {
        val f = Fixture()
        f.config(version = "qa-A", user = "qa-identity-a")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
        f.queue.drain()

        val startup = ColdStart(f.app)
        f.config(version = "qa-B", user = "qa-identity-b", endpoint = "https://other.invalid/events")
        startup.recover()
        startup.auditor.onConfig(startup.source.state.value)
        startup.queue.drain()
        val reportForB = startup.auditor.log.peek(10).single()
        assertEquals("qa-identity-b", reportForB.identity.user)
        auditFile(f.app, "queue.recovery").writeText("3 ${reportForB.id}")
        f.config(version = "qa-A", user = "qa-identity-a")

        val delivery = Delivery()
        assertEquals(1, readableRestart(f.app, delivery).flushNow().sent)
        val reportForA = delivery.events.single()
        assertEquals(AuditAction.CONFIG_APPLIED, reportForA.action)
        assertEquals("qa-identity-a", reportForA.identity.user)
        assertTrue(reportForA.detail.contains("config_version=qa-A"))
        assertTrue(reportForA.detail.contains("discarded_pending=3"))
        assertFalse(reportForA.detail.contains("qa-B"))
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun reusedDiscardReportDoesNotSuppressAnOrdinaryConfigEventForANewVersion() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val startup = ColdStart(f.app)
        f.config(version = "one-b", endpoint = "https://other.invalid/events")
        startup.recover()
        startup.auditor.onConfig(startup.source.state.value)
        startup.queue.drain()
        val firstReport = startup.auditor.log.peek(10).single()
        auditFile(f.app, "queue.recovery").writeText("2 ${firstReport.id}")
        f.config(version = "two-b", endpoint = "https://other.invalid/events")

        val delivery = Delivery()
        val restart = readableRestart(f.app, delivery)
        restart.onConfig(f.app.config.state.value)

        assertEquals(2, restart.flushNow().sent)
        assertEquals(firstReport, delivery.events.first())
        val current = delivery.events.last()
        assertEquals(AuditAction.CONFIG_APPLIED, current.action)
        assertTrue(current.detail.contains("config_version=two-b"))
        assertFalse(current.detail.contains("discarded_pending"))
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun transientKeyReadFailureKeepsTheQueueWithoutCreatingASender() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        val original = f.auditor.log.peek(10)
        val key = auditFile(f.app, "queue.provenance.key")
        val bytes = key.readBytes()
        assertTrue(key.delete())
        assertTrue(key.mkdir())
        val delivery = Delivery()
        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        startup.recover()

        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(delivery.settings.isEmpty())
        assertEquals(original, startup.auditor.log.peek(10))

        assertTrue(key.delete())
        key.writeBytes(bytes)
        assertEquals(original.size, startup.auditor.flushNow().sent)
        assertEquals(original, delivery.events)
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun coldStartDeliversTheQueueOnlyToItsProvenRecipient() {
        for (endpoint in listOf("https://siem.invalid/events", "tls://siem.invalid:6514")) {
            val f = Fixture()
            val original = f.config(endpoint = endpoint, token = "qa-a")
            f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, path = "fixture/old.txt")
            f.queue.drain()
            val pending = f.auditor.log.peek(10)

            val delivery = Delivery()
            val coldStart = ColdStart(f.app, senderFactory = delivery::sender)
            assertEquals(0, coldStart.auditor.flushNow().sent)
            assertTrue(delivery.settings.isEmpty())
            assertEquals(pending, coldStart.auditor.log.peek(10))

            f.config(version = "two", endpoint = endpoint, token = "qa-a")
            coldStart.recover()
            assertEquals(pending.size, coldStart.auditor.flushNow().sent)
            assertEquals(listOf(original.policy.audit), delivery.settings)
            assertEquals(pending, delivery.events)
        }
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun coldStartDiscardsTheOldQueueWhenAnyRecipientFieldChanges() {
        val changes = mapOf<String, Fixture.() -> Unit>(
            "endpoint" to { config(endpoint = "https://other.invalid/events", token = "qa-a") },
            "token" to { config(token = "qa-b") },
            "identity" to { config(user = "other-fixture-user", token = "qa-a") },
            "format" to { config(token = "qa-a", format = "cef") },
            "transport" to { config(endpoint = "tls://siem.invalid:6514", token = "qa-a") },
        )
        for ((field, change) in changes) {
            val f = Fixture()
            f.auditor.onConfig(f.turnOff())
            f.queue.drain()
            f.config(token = "qa-a")
            f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, path = "fixture/old.txt")
            f.queue.drain()
            val previousIds = f.auditor.log.peek(10).map { it.id }.toSet()
            val delivery = Delivery()
            val coldStart = ColdStart(f.app, senderFactory = delivery::sender)
            assertEquals(0, coldStart.auditor.flushNow().sent)
            change(f)
            coldStart.recover()
            coldStart.auditor.flushNow()

            assertTrue(field, delivery.events.none { it.id in previousIds })
            assertEquals(field, listOf(AuditAction.CONFIG_APPLIED), delivery.events.map { it.action })
            assertTrue(field, delivery.events.single().detail.contains("discarded_pending=2"))
        }
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun coldStartDiscardsMixedRollbackLegacyTruncatedAndTamperedQueues() {
        val cases = listOf("mixed", "rollback", "legacy", "truncated", "tampered", "other key", "missing key")
        for (case in cases) {
            val f = Fixture()
            f.auditor.onConfig(f.turnOff())
            f.queue.drain()
            f.config()
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "fixture/old.txt")
            f.queue.drain()
            val queueFile = File(f.app.noBackupFilesDir, "audit/queue.jsonl")
            val key = File(f.app.noBackupFilesDir, "audit/queue.provenance.key")
            var extraRows = 0
            when (case) {
                "mixed" -> {
                    val original = queueFile.readText()
                    f.config(user = "other-fixture-user")
                    f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "fixture/other.txt")
                    f.queue.drain()
                    val otherRows = queueFile.readLines().filter { it.startsWith("{") }
                    f.config()
                    otherRows.forEach { queueFile.appendText("$it\n") }
                    // Restore old signed rows through the filesystem double to simulate a mixed held queue.
                    queueFile.appendText(original.lines().filter { it.startsWith("{") }.joinToString("\n", postfix = "\n"))
                    extraRows += otherRows.size + 2
                }
                "rollback" -> {
                    val oldWriter = f.auditor.log.peek(10).last().copy(id = "rollback-row", path = "fictional/rollback.txt")
                    queueFile.appendText(AuditCodec.toJson(oldWriter).toString() + "\n")
                    extraRows++
                }
                "legacy" -> queueFile.writeText(f.auditor.log.peek(10).joinToString("\n") { AuditCodec.toJson(it).toString() })
                "truncated" -> {
                    queueFile.appendText("{\"id\":")
                    extraRows++
                }
                "tampered" -> queueFile.writeText(queueFile.readText().replace("fixture/old.txt", "fixture/tampered.txt"))
                "other key" -> key.writeBytes(ByteArray(32) { 1 })
                "missing key" -> key.delete()
            }
            val previousIds = f.auditor.log.peek(10).map { it.id }.toSet()
            val delivery = Delivery()
            val coldStart = ColdStart(f.app, senderFactory = delivery::sender)
            coldStart.recover()
            coldStart.auditor.flushNow()

            assertTrue(case, delivery.events.none { it.id in previousIds })
            assertEquals(case, listOf(AuditAction.CONFIG_APPLIED), delivery.events.map { it.action })
            assertTrue(case, delivery.events.single().detail.contains("discarded_pending=${previousIds.size + extraRows}"))
        }
    }

    @Test fun queueProofAndKeyAreLocalAndDoNotAppearInWireEvents() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            server.start()
            val f = Fixture()
            val endpoint = server.url("/fixture").toString()
            val token = "fixture-credential"
            val email = "fixture-user@example.invalid"
            f.config(endpoint = endpoint, token = token, email = email)
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
            f.queue.drain()

            val dir = File(f.app.noBackupFilesDir, "audit")
            val key = File(dir, "queue.provenance.key").readBytes()
            assertEquals(32, key.size)
            val lines = File(dir, "queue.jsonl").readLines().filter(String::isNotBlank)
            val events = f.auditor.log.peek(10)
            assertEquals(events, lines.map(AuditCodec::parseLine)) // The unchanged 1.2.0 decoder accepts extra keys.
            val proofs = lines.map { it.substringAfter("\"_queue_proof\":\"").substringBefore('"') }
            assertTrue(proofs.all { Base64.getDecoder().decode(it).size == 32 })
            assertEquals(events.size, f.auditor.flushNow().sent)

            val outputs = listOf(
                server.takeRequest().body.readUtf8(),
                AuditCodec.httpBody(events, AuditFormat.CEF).first,
                AuditCodec.syslogFrame(events.last(), AuditFormat.JSON),
                f.app.getSharedPreferences("audit", Context.MODE_PRIVATE).all.toString(),
                f.auditor.status.value.toString(),
            )
            for (value in listOf(endpoint, token, "_queue_proof", Base64.getEncoder().encodeToString(key)) + proofs) {
                assertTrue(outputs.none { it.contains(value) })
            }
            assertTrue(outputs.first().contains(email))
        }
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun keyWriteFailureQueuesUnsignedEventsWithAnErrorAndThenFailsRecoveryClosed() {
        val f = Fixture()
        f.config()
        val key = File(f.app.noBackupFilesDir, "audit/queue.provenance.key")
        assertTrue(key.mkdirs())
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        assertEquals(2, f.auditor.log.size())
        assertEquals("Could not sign audit event", f.auditor.status.value.lastError)

        assertTrue(key.delete())
        val delivery = Delivery()
        val coldStart = ColdStart(f.app, senderFactory = delivery::sender)
        coldStart.recover()
        assertEquals(1, coldStart.auditor.flushNow().sent)
        assertEquals(AuditAction.CONFIG_APPLIED, delivery.events.single().action)
        assertTrue(delivery.events.single().detail.contains("discarded_pending=2"))
    }

    @Test fun eventWriteFailureReportsTheLossWithoutCachingUnwrittenEvents() {
        val f = Fixture()
        f.config()
        val queueFile = File(f.app.noBackupFilesDir, "audit/queue.jsonl")
        assertTrue(queueFile.mkdirs())
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()

        assertEquals(0, f.auditor.log.size())
        assertEquals(2L, f.auditor.status.value.dropped)
        assertEquals("Could not write audit event", f.auditor.status.value.lastError)
        assertEquals(KeyedAppState.SEVERITY_ERROR, auditDeliveryState(f.app, f.auditor).severity)
        assertTrue(auditDeliveryState(f.app, f.auditor).message.orEmpty().contains("Could not write audit event"))
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun coldStartPreservesPendingAuditUntilAReadablePolicyCanResolveIt() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
        f.queue.drain()
        val pending = f.auditor.log.peek(10)

        val coldStart = ColdStart(f.app)
        coldStart.auditor.onConfig(coldStart.source.state.value)
        coldStart.queue.drain()
        assertEquals(pending, coldStart.auditor.log.peek(10))

        // No endpoint is available during the failure, so this call never creates a sender.
        assertEquals(0, coldStart.auditor.flushNow().sent)
        assertEquals(pending, coldStart.auditor.log.peek(10))

        coldStart.recover()
        coldStart.auditor.onConfig(coldStart.source.state.value)
        coldStart.queue.drain()
        assertEquals(pending, coldStart.auditor.log.peek(10))
        coldStart.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        coldStart.queue.drain()
        assertEquals(pending.map { it.action } + AuditAction.OPEN, coldStart.auditor.log.peek(10).map { it.action })

        coldStart.disableAudit()
        coldStart.auditor.onConfig(coldStart.source.state.value)
        coldStart.queue.drain()
        assertEquals(0, coldStart.auditor.log.size())
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun firstReadableAuditOffCannotBeLostToALaterEnableBeforeTheObserverRuns() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
        f.queue.drain()
        val coldStart = ColdStart(f.app)

        coldStart.disableAudit()
        f.config()
        coldStart.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        coldStart.queue.drain()

        assertEquals(listOf(AuditAction.CONFIG_APPLIED, AuditAction.OPEN), coldStart.auditor.log.peek(10).map { it.action })
    }

    @Test fun configEventPrecedesActivityAlreadyQueuedBehindItsCallback() {
        val f = Fixture()
        f.auditor.onConfig(f.config())
        f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED, path = "fixture/document.txt")
        f.queue.drain()
        assertEquals(listOf("config_applied", "export_share"), f.auditor.log.peek(10).map { it.action.key })
    }

    private fun assertLegacyPreserved(build: (AuditEvent) -> List<AuditEvent>) {
        val f = Fixture()
        val settings = checkNotNull(f.config(includePaths = false).policy.audit)
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        val seed = AuditEvent("seed", 1000, AuditAction.OPEN, AuditOutcome.FAILURE, settings.identity,
            path = AuditSettings.hashPath("fixture/file"))
        val expected = build(seed)
        // Force a real rewrite in the same queue, including the rows that must survive unchanged.
        val dirty = seed.copy(detail = "NOT_FOUND: fixture/file")
        (expected + dirty).forEach { f.auditor.log.append(it, checkNotNull(provenance.proof(settings, it))) }
        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        restarted.onConfig(f.app.config.state.value)
        val clean = expected + dirty.copy(detail = "NOT_FOUND")
        assertEquals(clean, restarted.log.peek(10).filter { it.action != AuditAction.CONFIG_APPLIED })
        assertTrue(restarted.log.hasOnlyVerifiedEvents(provenance.verifier(settings)))
        restarted.flushNow()
        assertEquals(clean, delivery.events.filter { it.action != AuditAction.CONFIG_APPLIED })
    }

    @Test fun legacySyncAndViewerFailuresSurviveMigration() = assertLegacyPreserved { seed ->
        listOf(
            seed.copy(id = "sync", action = AuditAction.SYNC,
                detail = "mode=both; downloaded=2; uploaded=3; conflicts=1; errors=4"),
            seed.copy(id = "viewer", action = AuditAction.EXPORT_OPEN_WITH, detail = "no_viewer"),
            seed.copy(id = "copy", action = AuditAction.EXPORT_OPEN_WITH, detail = "saved_copy_unavailable"),
        )
    }

    @Test fun legacySuccessAndBlockedSurviveMigration() = assertLegacyPreserved { seed ->
        listOf(
            seed.copy(id = "success", outcome = AuditOutcome.SUCCESS, size = 123),
            seed.copy(id = "blocked", action = AuditAction.EXPORT_SHARE, outcome = AuditOutcome.BLOCKED,
                detail = "allow_export=false"),
        )
    }

    @Test fun onlyEffectiveBaseRemainsClearForManagedEmployeeAndEditedConnections() {
        val f = Fixture()
        val local = app.shareon.data.LocalStore(f.app)
        ReflectionHelpers.setField(f.app, "local", local)
        val rm = f.app.getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
        shadowOf(rm).setApplicationRestrictions(Bundle().apply {
            putString("audit_endpoint", "https://siem.invalid/events")
            putBoolean("audit_include_paths", false)
            putBoolean("lock_connections", false)
            putString("connections_json", """[
                {"id":"managed","protocol":"sftp","host":"fixture.invalid","share":"base-managed"},
                {"id":"edited","protocol":"sftp","host":"fixture.invalid","share":"before-edit"}
            ]""")
        })
        f.app.config.reload()
        val managed = requireNotNull(f.app.connectionById("managed"))
        local.upsert(managed.copy(id = "employee", share = "base-employee"))
        local.upsert(managed.copy(id = "edited", share = "base-edited"))
        for (id in listOf("managed", "employee", "edited")) {
            val conn = requireNotNull(f.app.connectionById(id))
            assertEquals(id != "employee", conn.managed)
            assertEquals("base-$id", conn.share)
            val path = "folder-$id/file-$id"
            val target = "folder-$id/destination-$id"
            f.auditor.record(AuditAction.RENAME, AuditOutcome.FAILURE, conn, path, target,
                detail = "NOT_FOUND: ${conn.share}/$path -> $target")
            f.queue.drain()
            val event = f.auditor.log.peek(10).last { it.action == AuditAction.RENAME }
            assertEquals(conn.share, event.share)
            assertEquals(AuditSettings.hashPath(path), event.path)
            assertEquals(AuditSettings.hashPath(target), event.target)
            assertEquals("NOT_FOUND", event.detail)
            println("$id share=${event.share} path=${event.path} target=${event.target} detail=${event.detail}")
            val outputs = AuditFormat.entries.map { AuditCodec.httpBody(listOf(event), it).first } +
                listOf(AuditFormat.JSON, AuditFormat.CEF).map { AuditCodec.syslogFrame(event, it) }
            for (output in outputs) {
                assertTrue(event.share in output)
                assertTrue(event.path in output && event.target in output)
                for (marker in listOf("before-edit", "folder-$id", "file-$id", "destination-$id")) {
                    assertFalse(marker in output)
                }
            }
        }
    }

    @Test fun signedLegacyFailuresAreCleanedBeforeDiskReplayAndAllFiveWireFormats() {
        val f = Fixture()
        val settings = checkNotNull(f.config(includePaths = false).policy.audit)
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        val cases = listOf(
            AuditAction.OPEN to "NOT_FOUND",
            AuditAction.OPEN to "ACCESS_DENIED",
            AuditAction.UPLOAD to "ALREADY_EXISTS",
            AuditAction.UPLOAD to "NOT_FOUND",
            AuditAction.RENAME to "NOT_FOUND",
            AuditAction.RENAME to "ALREADY_EXISTS",
            AuditAction.DELETE to "NOT_FOUND",
            AuditAction.CONNECT to "CERTIFICATE",
            AuditAction.CREATE_FOLDER to "UNKNOWN",
            AuditAction.EXPORT_SHARE to "ACCESS_DENIED",
            AuditAction.EXPORT_SAVE to "UNKNOWN",
            AuditAction.SAVE_OFFLINE to "NOT_FOUND",
        )
        val expected = cases.mapIndexed { index, (action, kind) ->
            val event = AuditEvent(
                "legacy-$index", 1000L + index, action, AuditOutcome.FAILURE, settings.identity,
                host = "configured.invalid",
                protocol = if (index < 7) "smb" else listOf("webdavs", "ftp", "s3", "gdrive", "onedrive")[index - 7],
                path = AuditSettings.hashPath("qa-dir/qa-file"), target = AuditSettings.hashPath("qa-target"),
                detail = if (kind == "UNKNOWN") "qa-opaque" else "$kind: qa-subject.invalid/qa-dir/qa-file",
            )
            f.auditor.log.append(event, checkNotNull(provenance.proof(settings, event)))
            event.copy(detail = kind)
        }
        val control = expected.first().copy(id = "control", outcome = AuditOutcome.SUCCESS, detail = "")
        f.auditor.log.append(control, checkNotNull(provenance.proof(settings, control)))
        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        restarted.onConfig(f.app.config.state.value)
        val disk = auditFile(f.app, "queue.jsonl").readText()
        assertTrue(restarted.log.hasOnlyVerifiedEvents(provenance.verifier(settings)))
        restarted.flushNow()
        val events = delivery.events.filter { it.action != AuditAction.CONFIG_APPLIED }
        val outputs = listOf(disk) + AuditFormat.entries.map { AuditCodec.httpBody(events, it).first } +
            listOf(AuditFormat.JSON, AuditFormat.CEF).map { format ->
                events.joinToString { AuditCodec.syslogFrame(it, format) }
            }
        assertEquals(6, outputs.size)
        outputs.forEachIndexed { index, output ->
            assertTrue("host in output $index", "configured.invalid" in output)
            assertFalse("free text in output $index", "qa-" in output)
        }
        assertEquals(expected + control, events)
    }

    @Test fun ftpSyncSummaryAllowsOnlyFixedCodesAndCompleteCountersAcrossRestart() {
        val f = Fixture()
        f.config(includePaths = false)
        val valid = "SIZE_MISMATCH; downloaded=0; uploaded=4; conflicts=0; errors=1"
        val invalid = listOf("$valid REPLY_MARK", valid.replace("=4", "=-4"),
            valid.replace("=4", "=NAME_MARK"), valid.replace("SIZE_MISMATCH", "PATH_MARK"))
        for (detail in invalid + valid) {
            f.auditor.record(AuditAction.SYNC, AuditOutcome.FAILURE, path = "PATH_MARK/NAME_MARK", detail = detail)
        }
        f.auditor.record(AuditAction.UPLOAD, AuditOutcome.FAILURE, detail = valid)
        f.queue.drain()
        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        restarted.onConfig(f.app.config.state.value)
        val raw = auditFile(f.app, "queue.jsonl").readText()
        for (marker in listOf("REPLY_MARK", "NAME_MARK", "PATH_MARK")) assertFalse(marker in raw)
        restarted.flushNow()
        val errors = delivery.events.filter { it.outcome == AuditOutcome.FAILURE }
        assertEquals(List(invalid.size) { "UNKNOWN" } + valid + "UNKNOWN", errors.map { it.detail })
    }

    @Test fun allowingPathsDoesNotAuthorizeExceptionTextInNewOrLegacyFailures() {
        val f = Fixture()
        val settings = checkNotNull(f.config(includePaths = true).policy.audit)
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        val legacy = AuditEvent("visible", 1, AuditAction.CONNECT, AuditOutcome.FAILURE, settings.identity,
            path = "allowed", detail = "CERTIFICATE: qa-alt.invalid")
        f.auditor.log.append(legacy, checkNotNull(provenance.proof(settings, legacy)))
        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        restarted.record(AuditAction.UPLOAD, AuditOutcome.FAILURE, path = "allowed", detail = "qa-file")
        val failures = restarted.log.peek(10).filter { it.outcome == AuditOutcome.FAILURE }
        assertEquals(listOf("allowed", "allowed"), failures.map { it.path })
        assertEquals(listOf("CERTIFICATE", "UNKNOWN"), failures.map { it.detail })
        restarted.flushNow()
        assertEquals(failures, delivery.events.filter { it.outcome == AuditOutcome.FAILURE })
    }

    @Test fun legacyProofIsCheckedBeforeReplacingFreeText() {
        val f = Fixture()
        val settings = checkNotNull(f.config(includePaths = false).policy.audit)
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        val signed = AuditEvent("legacy", 1, AuditAction.OPEN, AuditOutcome.FAILURE, settings.identity, detail = "NOT_FOUND")
        val forged = signed.copy(detail = "NOT_FOUND: qa-file")
        f.auditor.log.append(forged, checkNotNull(provenance.proof(settings, signed)))
        val delivery = Delivery()
        readableRestart(f.app, delivery).flushNow()
        assertFalse(delivery.events.any { it.id == signed.id })
    }

    @Test fun tighteningPathsCleansStoredAndUnwrittenDetailsEvenAfterRelaxation() {
        val f = Fixture()
        val settings = checkNotNull(f.config().policy.audit)
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        val stored = AuditEvent("visible", 1, AuditAction.RENAME, AuditOutcome.FAILURE, settings.identity,
            path = "qa-source", target = "qa-target", detail = "ALREADY_EXISTS: qa-target")
        f.auditor.log.append(stored, checkNotNull(provenance.proof(settings, stored)))
        f.auditor.record(AuditAction.UPLOAD, AuditOutcome.FAILURE, path = "qa-upload", detail = "qa-opaque")
        f.config("strict", includePaths = false)
        f.config("relaxed")
        f.queue.drain()
        val events = f.auditor.log.peek(10).filter { it.outcome == AuditOutcome.FAILURE }
        assertEquals(listOf(AuditSettings.hashPath("qa-source"), AuditSettings.hashPath("qa-upload")), events.map { it.path })
        assertEquals(AuditSettings.hashPath("qa-target"), events.first().target)
        assertEquals(listOf("ALREADY_EXISTS", "UNKNOWN"), events.map { it.detail })
        assertTrue(f.auditor.log.hasOnlyVerifiedEvents(provenance.verifier(settings)))
    }

    @Test fun queuedUploadFailureDoesNotRetainUrisOrCredentialFields() {
        val f = Fixture()
        try {
            f.config(includePaths = false)
            f.auditor.record(AuditAction.UPLOAD, AuditOutcome.FAILURE, path = "private-file.txt",
                detail = "HTTP 503 https://qa-user:qa-password@qa-private-host/private-project?access_token=qa-url-token {\"refresh_token\":\"qa-field-token\"}")
            f.queue.drain()
            val events = f.auditor.log.peek(10)
            assertEquals(listOf("config_applied", "file_upload"), events.map { it.action.key })
            val event = events.last()
            assertEquals("UNKNOWN", event.detail)
            assertTrue(event.path.startsWith("sha256:"))
            for (marker in listOf("qa-user", "qa-password", "qa-private-host", "private-project", "qa-url-token", "qa-field-token"))
                assertTrue(marker, !event.detail.contains(marker))
        } finally { f.queue.shutdownNow() }
    }
    @Test fun activityRecordsItsConfigurationBeforeAnObserverCallbackArrives() {
        val f = Fixture()
        val state = f.config()
        f.auditor.record(AuditAction.EXPORT_SHARE, AuditOutcome.BLOCKED)
        f.queue.drain()
        assertEquals(listOf("config_applied", "export_share"), f.auditor.log.peek(10).map { it.action.key })
        f.auditor.onConfig(state)
        f.queue.drain()
        assertEquals(2, f.auditor.log.size())
    }

    @Test fun rapidRecipientReturnDiscardsBothPersistedAndUnwrittenActivity() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val auditor = f.auditor
        f.config(endpoint = "https://a.invalid/events")
        auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "old-a.txt")
        f.queue.drain()
        f.config(version = "only-b", user = "only-b-user", endpoint = "https://b.invalid/events")
        auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "only-b.txt")
        f.config(endpoint = "https://a.invalid/events")
        auditor.record(AuditAction.DELETE, AuditOutcome.SUCCESS, path = "new-a.txt")
        f.queue.drain()
        assertEquals(2, auditor.flushNow().sent)
        assertEquals(listOf("new-a.txt"), delivery.events.filter { it.action != AuditAction.CONFIG_APPLIED }.map { it.path })
        assertEquals(listOf("a.invalid"), delivery.settings.map { it.host })
        assertEquals(3L, auditor.status.value.dropped)
        val restarted = readableRestart(f.app, Delivery())
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(3L, restarted.status.value.dropped)
    }

    @Test fun recipientChangeBeforeFirstDeliverySurvivesRestartAndRetry() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config("only-A-version", "only-A-user", endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "only-A-document.txt")
        f.queue.drain()
        f.config("only-B-version", "only-B-user", endpoint = "https://b.invalid/events")
        f.auditor.record(AuditAction.DELETE, AuditOutcome.SUCCESS, path = "only-B-document.txt")
        f.queue.drain()

        val restarted = readableRestart(f.app, delivery)
        delivery.failNext = true
        assertEquals(2, restarted.flushNow().remaining)
        assertEquals(2L, restarted.status.value.discards[DiscardCause.RECIPIENT_CHANGED])
        assertEquals(2, restarted.flushNow().sent)
        assertEquals(0, restarted.log.size())
        assertEquals(2L, restarted.status.value.dropped)
        assertEquals("", delivery.payloads("a.invalid"))
        val deliveredToB = delivery.payloads("b.invalid")
        for (marker in listOf("version", "user", "document.txt")) {
            assertTrue("Missing authorized marker $marker", deliveredToB.contains("only-B-$marker"))
            assertFalse("Unexpected previous marker $marker", deliveredToB.contains("only-A-$marker"))
        }
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    fun recoveryRetainsOperationalOverflowAlongsidePolicyDiscards() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val queue = AuditLog(auditFile(f.app, "queue.jsonl"), maxEvents = 2)
        ReflectionHelpers.setField(f.auditor, "log", queue)
        f.config(endpoint = "https://a.invalid/events")
        repeat(3) { f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS) }
        f.queue.drain()
        assertEquals(2L, queue.dropped)
        assertEquals(2, queue.size())

        val startup = ColdStart(f.app, senderFactory = delivery::sender)
        f.config(endpoint = "https://b.invalid/events")
        startup.recover()
        assertEquals(1, startup.auditor.flushNow().sent)
        assertEquals(2L, startup.auditor.log.dropped)
        assertEquals(2L, startup.auditor.status.value.discards[DiscardCause.UNVERIFIED])
        assertEquals(KeyedAppState.SEVERITY_ERROR, auditDeliveryState(f.app, startup.auditor).severity)

        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(2L, restarted.log.dropped)
        assertEquals(2L, restarted.status.value.discards[DiscardCause.UNVERIFIED])
        val state = auditDeliveryState(f.app, restarted)
        assertEquals(KeyedAppState.SEVERITY_ERROR, state.severity)
        assertTrue(state.data.orEmpty().contains("dropped=4"))
        assertTrue(state.data.orEmpty().contains("operational_dropped=2"))
        assertTrue(state.data.orEmpty().contains("unverified=2"))

        f.turnOff()
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(0L, restarted.log.dropped)
        assertFalse(restarted.mdmStates(f.app.config.state.value, restarted.status.value).any { it.key == "audit_delivery" })
    }

    @Test
    @Config(shadows = [FailingManagedRestrictionsShadow::class])
    @android.annotation.SuppressLint("RestrictedApi")
    fun disabledAuditSchedulesLocalRetryAfterTheFirstReadablePolicyFailsToPurge() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "superseded.txt")
        f.queue.drain()
        val queue = auditFile(f.app, "queue.jsonl")
        val pending = f.auditor.log.peek(10)
        val requests = mutableListOf<OneTimeWorkRequest>()
        val startup = ColdStart(f.app, enqueueWork = { _, request -> requests += request }, senderFactory = delivery::sender)
        assertEquals(0, startup.auditor.flushNow().sent)
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        startup.disableAudit()
        assertEquals(pending, startup.auditor.log.peek(10))
        val retry = requests.single()
        assertEquals(AuditReconciliationWorker::class.java.name, retry.workSpec.workerClassName)
        assertEquals(NetworkType.NOT_REQUIRED, retry.workSpec.constraints.requiredNetworkType)

        assertTrue(blockedRewrite.delete())
        // Run the same reconciliation entry point as the scheduled worker, with no second policy callback.
        assertTrue(startup.auditor.reconcileNow())
        assertEquals(0, AuditLog(queue).size())
        assertEquals(2L, AuditLog(queue).discardCounts()[DiscardCause.AUDIT_DISABLED])
        assertTrue(startup.auditor.reconcileNow())
        assertEquals(2L, AuditLog(queue).discardCounts()[DiscardCause.AUDIT_DISABLED])
        assertTrue(delivery.settings.isEmpty())

        f.config(endpoint = "https://b.invalid/events")
        assertEquals(0, startup.auditor.flushNow().sent)
        assertTrue(delivery.events.isEmpty())
        assertEquals(2L, startup.auditor.status.value.discards[DiscardCause.AUDIT_DISABLED])
    }

    @Test fun unreadableDiscardCounterReportsErrorAcrossAuditEntryPoints() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val config = f.config(endpoint = "https://fixture-collector.invalid/events")
        val counter = auditFile(f.app, "queue.jsonl.dropped")
        f.auditor.log.dropped = 1L
        val reporter = RecordingKeyedAppStatesReporter()
        ReflectionHelpers.setField(f.auditor, "reporter", reporter)
        assertTrue(counter.setReadable(false))
        try {
            fun assertGenericError() {
                val last = reporter.states.last { it.key == "audit_delivery" }
                assertEquals(KeyedAppState.SEVERITY_ERROR, last.severity)
                assertEquals("queue_status=unavailable", last.data)
                assertFalse(last.message.orEmpty().contains("fixture-collector"))
                reporter.states.clear()
            }
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
            f.queue.drain()
            assertGenericError()
            f.auditor.onConfig(config)
            f.queue.drain()
            assertGenericError()
            assertTrue(f.auditor.flushNow().error != null)
            assertGenericError()
            f.auditor.refresh()
            assertGenericError()
        } finally {
            assertTrue(counter.setReadable(true))
        }
        assertEquals(null, f.auditor.flushNow().error)
        assertEquals(1L, f.auditor.status.value.dropped)
    }

    @Test fun corruptQueueHeaderReportsAnErrorToTheEmm() {
        assertEmmNotifiedOfUnreadableQueue { file ->
            file.writeText("#audit-discards {corrupt-fixture-header\n" + file.readText())
        }
    }

    @Test fun unreadableQueueFileReportsAnErrorToTheEmm() {
        assertEmmNotifiedOfUnreadableQueue { file -> assertTrue(file.setReadable(false)) }
    }

    private fun assertEmmNotifiedOfUnreadableQueue(breakQueue: (File) -> Unit) {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(user = "fixture-user", endpoint = "https://fixture-collector.invalid/events", token = "fixture-token")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "fixture-document.txt")
        f.queue.drain()
        val queue = auditFile(f.app, "queue.jsonl")
        breakQueue(queue)
        try {
            val restarted = readableRestart(f.app, delivery)
            val reporter = RecordingKeyedAppStatesReporter()
            ReflectionHelpers.setField(restarted, "reporter", reporter)
            restarted.record(AuditAction.DELETE, AuditOutcome.SUCCESS)
            val report = reporter.states.single { it.key == "audit_delivery" }
            assertEquals(KeyedAppState.SEVERITY_ERROR, report.severity)
            assertEquals("queue_status=unavailable", report.data)
            for (marker in listOf("fixture-user", "fixture-collector", "fixture-token", "fixture-document", "corrupt-fixture")) {
                assertFalse((report.message.orEmpty() + report.data).contains(marker))
            }
            assertTrue(restarted.flushNow().error != null)
            assertEquals(KeyedAppState.SEVERITY_ERROR, reporter.states.last { it.key == "audit_delivery" }.severity)
            assertTrue(delivery.events.isEmpty())
        } finally {
            queue.setReadable(true)
        }
    }

    @Test fun historicalDiscardsStayVisibleWithoutMaskingAnActiveDeliveryFailure() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        f.config(endpoint = "https://b.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()

        assertEquals(2, f.auditor.flushNow().sent)
        fun assertDeliveryState(auditor: Auditor, severity: Int) {
            val state = auditDeliveryState(f.app, auditor)
            assertEquals(severity, state.severity)
            assertTrue(state.data.orEmpty().contains("recipient_changed=2"))
            assertTrue(state.data.orEmpty().contains("dropped=2"))
        }
        assertDeliveryState(f.auditor, KeyedAppState.SEVERITY_INFO)
        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertDeliveryState(restarted, KeyedAppState.SEVERITY_INFO)

        restarted.record(AuditAction.DELETE, AuditOutcome.SUCCESS)
        delivery.failNext = true
        assertEquals(1, restarted.flushNow().remaining)
        assertDeliveryState(restarted, KeyedAppState.SEVERITY_ERROR)
        assertTrue(auditDeliveryState(f.app, restarted).message.orEmpty().contains("Synthetic receiver unavailable"))
        val retry = readableRestart(f.app, delivery)
        retry.refresh()
        assertDeliveryState(retry, KeyedAppState.SEVERITY_ERROR)
        assertEquals(1, retry.flushNow().sent)
        assertDeliveryState(retry, KeyedAppState.SEVERITY_INFO)

        val recovered = readableRestart(f.app, delivery)
        assertEquals(0, recovered.flushNow().sent)
        assertDeliveryState(recovered, KeyedAppState.SEVERITY_INFO)
    }

    private fun auditDeliveryState(app: ShareonApp, auditor: Auditor): KeyedAppState =
        auditor.mdmStates(app.config.state.value, auditor.status.value).single { it.key == "audit_delivery" }

    @Test fun replayOfTransitionWithAnUnwrittenEventKeepsItsOriginalCount() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "unwritten.txt")

        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        f.config(endpoint = "https://b.invalid/events")
        val journal = File(f.app.noBackupFilesDir, "audit-transitions")
        val pendingJournal = journal.readText()
        assertTrue(blockedRewrite.delete())
        f.queue.drain()
        assertEquals(0, f.auditor.flushNow().sent)
        assertEquals(3L, f.auditor.status.value.discards[DiscardCause.RECIPIENT_CHANGED])

        // Restore the pending journal as if the queue committed before journal cleanup.
        journal.writeText(pendingJournal)
        repeat(2) {
            val restarted = readableRestart(f.app, delivery)
            assertEquals(0, restarted.flushNow().sent)
            assertEquals(3L, restarted.status.value.discards[DiscardCause.RECIPIENT_CHANGED])
        }
        assertTrue(delivery.events.isEmpty())
    }

    @Test fun restartRetainsOnlyVerifiedRowsFromAnOrdinaryMixedQueue() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        val config = f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "a-first.txt")
        f.auditor.record(AuditAction.DELETE, AuditOutcome.SUCCESS, path = "a-second.txt")
        f.queue.drain()
        val legitimate = f.auditor.log.peek(10)
        val foreign = legitimate.last().copy(id = "foreign", path = "foreign-document.txt")
        val settings = checkNotNull(config.policy.audit).copy(endpoint = "https://b.invalid/events")
        val provenance = AuditQueueProvenance(auditFile(f.app, "queue.jsonl").parentFile!!)
        f.auditor.log.append(foreign, checkNotNull(provenance.proof(settings, foreign)))
        f.auditor.log.append(foreign.copy(id = "unsigned", path = "unsigned-document.txt"))

        val restarted = readableRestart(f.app, delivery)
        assertEquals(legitimate.size, restarted.flushNow().sent)
        assertEquals(legitimate, delivery.events)
        assertEquals("", delivery.payloads("b.invalid"))
        assertFalse(delivery.payloads("a.invalid").contains("foreign-document.txt"))
        assertFalse(delivery.payloads("a.invalid").contains("unsigned-document.txt"))
        assertEquals(2L, restarted.status.value.discards[DiscardCause.UNVERIFIED])
        val again = readableRestart(f.app, delivery)
        assertEquals(0, again.flushNow().sent)
        assertEquals(2L, again.status.value.discards[DiscardCause.UNVERIFIED])
    }

    @Test fun selectedBatchIsRecheckedAfterSenderPreparation() {
        val delivery = Delivery()
        lateinit var f: Fixture
        var inject = true
        f = Fixture { settings ->
            if (inject) {
                inject = false
                val legitimate = f.auditor.log.peek(10).last()
                f.auditor.log.append(legitimate.copy(id = "unsigned-late", path = "late-document.txt"))
            }
            delivery.sender(settings)
        }
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "authorized.txt")
        f.queue.drain()

        assertEquals(0, f.auditor.flushNow().sent)
        assertEquals("", delivery.payloads("a.invalid"))
        assertEquals(2, f.auditor.flushNow().sent)
        assertFalse(delivery.payloads("a.invalid").contains("late-document.txt"))
        assertEquals(1L, f.auditor.status.value.discards[DiscardCause.UNVERIFIED])
    }

    @Test fun interruptedQueueRewriteCannotResurrectAnEarlierRecipientAfterRestart() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config("old-A-version", "old-A-user", endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "old-A-document.txt")
        f.queue.drain()
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        f.config("only-B-version", "only-B-user", endpoint = "https://b.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "only-B-document.txt")
        f.config("new-A-version", "old-A-user", endpoint = "https://a.invalid/events")
        assertEquals(0, f.auditor.flushNow().sent)
        assertTrue(delivery.settings.isEmpty())
        f.queue.shutdownNow()

        val journal = File(f.app.noBackupFilesDir, "audit-transitions").readText()
        for (marker in listOf("old-A", "only-B", "new-A", "a.invalid", "b.invalid", "document")) {
            assertFalse("Journal contains $marker", journal.contains(marker))
        }
        assertTrue(blockedRewrite.delete())
        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(3L, restarted.status.value.discards[DiscardCause.RECIPIENT_CHANGED])
        assertEquals(0, restarted.log.size())
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(3L, restarted.status.value.dropped)
    }

    @Test fun aWriteHeldByFailedReconciliationResumesForTheCurrentRecipient() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "superseded.txt")
        f.queue.drain()
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(blockedRewrite.mkdir())
        f.config(endpoint = "https://b.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "authorized.txt")
        f.queue.drain()
        assertTrue(blockedRewrite.delete())

        assertEquals(2, f.auditor.flushNow().sent)
        assertEquals("", delivery.payloads("a.invalid"))
        assertTrue(delivery.payloads("b.invalid").contains("authorized.txt"))
        assertFalse(delivery.payloads("b.invalid").contains("superseded.txt"))
        assertEquals(2L, f.auditor.status.value.discards[DiscardCause.RECIPIENT_CHANGED])
    }

    @Test fun backupTransitionJournalSurvivesPrimaryFailureAndQueueRewriteFailure() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config(endpoint = "https://a.invalid/events")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "superseded.txt")
        f.queue.drain()
        val primary = File(f.app.noBackupFilesDir, "audit-transitions")
        val blockedRewrite = auditFile(f.app, "queue.jsonl.tmp")
        assertTrue(primary.mkdir())
        assertTrue(blockedRewrite.mkdir())
        f.config(endpoint = "https://b.invalid/events")
        f.config(endpoint = "https://a.invalid/events")
        f.queue.shutdownNow()

        assertTrue(primary.delete())
        assertTrue(blockedRewrite.delete())
        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertTrue(delivery.events.isEmpty())
        assertEquals(2L, restarted.status.value.discards[DiscardCause.RECIPIENT_CHANGED])
    }

    @Test fun disablingAuditCountsStoredAndUnwrittenActivityAcrossRestart() {
        val delivery = Delivery()
        val f = Fixture(delivery::sender)
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "stored-before-off.txt")
        f.queue.drain()
        f.auditor.record(AuditAction.DELETE, AuditOutcome.SUCCESS, path = "unwritten-before-off.txt")
        f.turnOff()
        assertEquals(0, f.auditor.flushNow().sent)
        assertEquals(3L, f.auditor.status.value.discards[DiscardCause.AUDIT_DISABLED])

        f.config()
        f.queue.drain()
        val restarted = readableRestart(f.app, delivery)
        assertEquals(0, restarted.flushNow().sent)
        assertEquals(3L, restarted.status.value.dropped)
        assertTrue(delivery.events.isEmpty())
    }

    @Test fun pendingEventsWithReplacedIdentityAreDiscardedWithoutReattribution() {
        val f = Fixture()
        val first = f.config("one", "first-user")
        f.auditor.onConfig(first)
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.config("two", "second-user")
        f.auditor.record(AuditAction.DELETE, AuditOutcome.BLOCKED)
        f.auditor.onConfig(first)
        f.queue.drain()
        val events = f.auditor.log.peek(10)
        // ADR-52 treats SIEM identity as provenance. Only events from the active identity survive.
        assertEquals(listOf("config_applied", "file_delete"), events.map { it.action.key })
        assertEquals(listOf("second-user", "second-user"), events.map { it.identity.user })
        assertTrue(events[0].detail.startsWith("config_version=two;"))
        assertTrue(events[0].time <= events[1].time)
        assertEquals(1L, f.auditor.status.value.dropped)
    }

    @Test fun staleDisabledCallbackCannotWipeNewlyEnabledActivity() {
        val f = Fixture()
        val disabled = f.source.state.value
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.auditor.onConfig(disabled)
        f.queue.drain()
        assertEquals(listOf("config_applied", "file_open"), f.auditor.log.peek(10).map { it.action.key })
    }

    @Test fun disablingAuditBeforeTheWriterDrainsLeavesNoPendingActivity() {
        val f = Fixture()
        f.auditor.onConfig(f.config())
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.auditor.onConfig(f.turnOff())
        f.queue.drain()
        assertEquals(0, f.auditor.log.size())
    }

    @Test fun staleEnabledCallbackCannotSuppressConfigurationAfterReenable() {
        val f = Fixture()
        val enabled = f.config()
        f.auditor.onConfig(enabled)
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        f.auditor.onConfig(f.turnOff())
        f.auditor.onConfig(enabled)
        f.queue.drain()
        f.config()
        f.auditor.onConfig(enabled)
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.queue.drain()
        assertEquals(listOf("config_applied", "file_open"), f.auditor.log.peek(10).map { it.action.key })
    }

    @Test fun sameRecipientKeepsCapturedPathPrivacyWhenPolicyRelaxesBeforeWriting() {
        val f = Fixture()
        f.config("one", includePaths = false)
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "private/document.txt")
        f.config("two", includePaths = true)
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "visible/document.txt")
        f.queue.drain()
        val events = f.auditor.log.peek(10)
        // ADR-52 tests privacy with the same SIEM identity. An identity change discards pending events.
        assertEquals(listOf("config_applied", "file_open", "config_applied", "file_open"), events.map { it.action.key })
        assertEquals(AuditSettings.hashPath("private/document.txt"), events[1].path)
        assertEquals("visible/document.txt", events[3].path)
        assertTrue(events.all { it.identity.user == "fixture-user" })
    }

    @Test fun transientPrivacyTighteningSurvivesWriterDelayAndRestart() {
        val f = Fixture()
        f.config("visible")
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS, path = "stored.txt")
        f.queue.drain()
        val original = f.auditor.log.peek(10).last()
        f.auditor.record(AuditAction.RENAME, AuditOutcome.SUCCESS, path = "unwritten.txt", target = "private-target.txt")
        f.config("strict", includePaths = false)
        f.config("relaxed")
        f.queue.drain()

        val delivery = Delivery()
        val restarted = readableRestart(f.app, delivery)
        restarted.flushNow()
        val activity = delivery.events.filter { it.action != AuditAction.CONFIG_APPLIED }
        assertEquals(listOf(AuditAction.OPEN, AuditAction.RENAME), activity.map { it.action })
        assertEquals(original.copy(path = AuditSettings.hashPath("stored.txt")), activity.first())
        assertEquals(AuditSettings.hashPath("unwritten.txt"), activity.last().path)
        assertEquals(AuditSettings.hashPath("private-target.txt"), activity.last().target)
        assertEquals(0L, restarted.status.value.dropped)
    }

    @Test fun repeatedCallbacksAndActivityDoNotDuplicateTheSameConfiguration() {
        val f = Fixture()
        val state = f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.auditor.record(AuditAction.DELETE, AuditOutcome.BLOCKED)
        f.auditor.onConfig(state)
        f.auditor.onConfig(state)
        f.queue.drain()
        assertEquals(listOf("config_applied", "file_open", "file_delete"), f.auditor.log.peek(10).map { it.action.key })
    }

    @Test fun offOnWithoutObserverCallbacksCannotResurrectOlderQueuedActivity() {
        val f = Fixture()
        f.config()
        f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
        f.turnOff()
        f.config()
        f.auditor.record(AuditAction.DELETE, AuditOutcome.BLOCKED)
        f.queue.drain()
        assertEquals(listOf("config_applied", "file_delete"), f.auditor.log.peek(10).map { it.action.key })
    }

    @Test fun flushAfterOffOnDiscardsPreviouslyQueuedActivityBeforeChoosingSender() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            server.start()
            val f = Fixture()
            val endpoint = server.url("/events").toString()
            f.auditor.onConfig(f.config(endpoint = endpoint))
            f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
            f.queue.drain()
            f.turnOff()
            f.config(endpoint = endpoint)
            val result = f.auditor.flushNow()
            assertEquals(0, result.sent)
            assertEquals(0, f.auditor.log.size())
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun flushCannotSendNewGenerationEventsThroughItsPreviousSender() {
        MockWebServer().use { oldServer ->
            MockWebServer().use { newServer ->
                oldServer.start()
                newServer.start()
                newServer.enqueue(MockResponse().setResponseCode(200))
                val f = Fixture()
                f.auditor.onConfig(f.config(endpoint = oldServer.url("/old").toString()))
                f.auditor.record(AuditAction.OPEN, AuditOutcome.SUCCESS)
                f.queue.drain()
                var requests = 0
                oldServer.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (++requests == 1) {
                            f.turnOff()
                            f.config(endpoint = newServer.url("/new").toString())
                            f.auditor.record(AuditAction.DELETE, AuditOutcome.BLOCKED)
                            f.queue.drain()
                        }
                        return MockResponse().setResponseCode(200)
                    }
                }
                val interrupted = f.auditor.flushNow()
                assertEquals(1, oldServer.requestCount)
                assertEquals(0, newServer.requestCount)
                assertTrue(interrupted.error != null)
                assertEquals(listOf("config_applied", "file_delete"), f.auditor.log.peek(10).map { it.action.key })
                val resumed = f.auditor.flushNow()
                assertEquals(2, resumed.sent)
                assertEquals(1, oldServer.requestCount)
                assertEquals(1, newServer.requestCount)
                assertEquals(0, f.auditor.log.size())
            }
        }
    }

}
