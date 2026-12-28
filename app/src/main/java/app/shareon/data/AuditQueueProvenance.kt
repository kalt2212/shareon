package app.shareon.data

import app.shareon.core.ErrorKind
import app.shareon.core.audit.AuditAction
import app.shareon.core.audit.AuditCodec
import app.shareon.core.audit.AuditEvent
import app.shareon.core.audit.AuditLog
import app.shareon.core.audit.AuditLog.DiscardCause
import app.shareon.core.audit.AuditOutcome
import app.shareon.core.audit.AuditSettings
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** These fields also form the recipient portion of the persisted ADR-48 proof. */
private fun AuditSettings.recipientFields(): List<Any?> {
    val endpoint = URI(endpoint)
    val auth = authHeader()
    return listOf(
        endpoint.scheme.lowercase(Locale.ROOT), endpoint.host.lowercase(Locale.ROOT), port,
        endpoint.rawPath.ifEmpty { "/" }, endpoint.rawQuery, endpoint.rawUserInfo,
        transport.name, format.key, auth?.first?.lowercase(Locale.ROOT), auth?.second,
    )
}

internal fun AuditSettings.sameRecipient(other: AuditSettings): Boolean =
    identity == other.identity && recipientFields() == other.recipientFields()

private val syncSummary = Regex(
    """(?:mode=(?:download|upload|both)|SIZE_MISMATCH|SIZE_UNAVAILABLE|SYNC_CONFLICT|FTP_RENAME_UNCERTAIN|FTP_UNSAFE_TARGET|FTP_TRANSFER_INTERRUPTED|FTP_SYNC_INCOMPLETE); downloaded=\d+; uploaded=\d+; conflicts=\d+; errors=\d+"""
)

/** Older writers stored "KIND: technical" or an arbitrary exception message. */
private fun AuditEvent.safeDetail(): String {
    if (outcome != AuditOutcome.FAILURE) return detail
    // These failures describe a completed sync, a local viewer outcome or a cancellation, not exception text.
    if (action == AuditAction.SYNC && syncSummary.matches(detail)) return detail
    if (action == AuditAction.EXPORT_OPEN_WITH && (detail == "no_viewer" || detail == "saved_copy_unavailable")) return detail
    if (action == AuditAction.EXPORT_SAVE && detail == "cancelled") return detail
    val code = detail.substringBefore(": ")
    return ErrorKind.entries.firstOrNull { it.name == code }?.name ?: ErrorKind.UNKNOWN.name
}

internal fun AuditEvent.withSafeDetail(): AuditEvent {
    val safe = safeDetail()
    return if (safe == detail) this else copy(detail = safe)
}

internal fun restrictAuditPaths(event: AuditEvent): AuditEvent = event.copy(
    path = AuditSettings.hashPath(event.path),
    target = AuditSettings.hashPath(event.target),
    detail = event.safeDetail(),
)

/** Authenticates each stored event and its SIEM settings with a local installation key. */
internal class AuditQueueProvenance(private val directory: File) {
    private val keyFile = File(directory, "queue.provenance.key")
    private val recoveryFile = File(directory, "queue.recovery")
    private val recoveryBackup = File(directory.parentFile, "audit-recovery.hold")
    private val transitionFile = File(directory.parentFile, "audit-transitions")
    private val transitionBackup = File(directory, "queue.transitions")
    private var transitionRevision = 0L

    data class Transition(val id: String, val cause: DiscardCause, val unwritten: Int, val queue: Boolean)

    private data class TransitionJournal(val revision: Long, val transitions: List<Transition>)

    fun readTransitions(): List<Transition> {
        val latest = listOfNotNull(readJournal(transitionFile), readJournal(transitionBackup)).maxByOrNull { it.revision }
        transitionRevision = latest?.revision ?: 0L
        return latest?.transitions.orEmpty()
    }

    private fun readJournal(file: File): TransitionJournal? = try {
        val lines = Files.readAllLines(file.toPath())
        val revision = lines.firstOrNull()?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw IOException("Could not read audit transition revision")
        val transitions = lines.drop(1).map { line ->
            val fields = line.split(' ')
            val cause = DiscardCause.entries.firstOrNull { it.key == fields.getOrNull(1) }
            val unwritten = fields.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 }
            val queue = fields.getOrNull(3)?.toBooleanStrictOrNull()
            if (fields.size != 4 || fields[0].isBlank() || cause == null || unwritten == null || queue == null) {
                throw IOException("Could not read audit transitions")
            }
            Transition(fields[0], cause, unwritten, queue)
        }
        TransitionJournal(revision, transitions)
    } catch (_: NoSuchFileException) {
        null
    }

    fun storeTransitions(transitions: List<Transition>) {
        // Keep the latest revision even when empty, so an older copy cannot replay a cleared transition.
        val revision = transitionRevision + 1
        val records = buildString {
            appendLine(revision)
            transitions.forEach { appendLine("${it.id} ${it.cause.key} ${it.unwritten} ${it.queue}") }
        }.toByteArray(Charsets.UTF_8)
        try {
            writeAtomically(transitionFile, records)
        } catch (_: IOException) {
            writeAtomically(transitionBackup, records)
        }
        transitionRevision = revision
    }

    /** A zero count holds the queue. A positive count records a discard before deleting anything. */
    data class Recovery(val count: Int = 0, val reportId: String = "")

    private fun readPrimaryRecovery(): Recovery? = try {
        val fields = Files.newBufferedReader(recoveryFile.toPath()).use { it.readLine() }.orEmpty().split(' ', limit = 2)
        val count = fields.first().toIntOrNull()
        val reportId = fields.getOrNull(1).orEmpty()
        if (count != null && count > 0 && reportId.isNotBlank()) Recovery(count, reportId) else Recovery()
    } catch (_: NoSuchFileException) {
        null
    }

    fun readRecovery(): Recovery? = readPrimaryRecovery() ?: try {
        Files.readAttributes(recoveryBackup.toPath(), BasicFileAttributes::class.java)
        Recovery()
    } catch (_: NoSuchFileException) {
        null
    }

    fun storeRecovery(recovery: Recovery) =
        writeAtomically(recoveryFile, "${recovery.count} ${recovery.reportId}".toByteArray(Charsets.UTF_8))

    fun holdRecovery() {
        try {
            if (readPrimaryRecovery() == null) storeRecovery(Recovery())
        } catch (_: IOException) {
            writeAtomically(recoveryBackup, byteArrayOf())
        }
    }

    fun finishRecovery() {
        Files.deleteIfExists(recoveryBackup.toPath())
        Files.deleteIfExists(recoveryFile.toPath())
    }

    fun matches(settings: AuditSettings, log: AuditLog): Boolean {
        val review = review(settings)
        return log.hasOnlyVerifiedEvents { event, proof -> review(AuditLog.Entry(event, proof)) != null }
    }

    fun verifier(settings: AuditSettings): (AuditEvent, String?) -> Boolean {
        val signers = privacySigners(settings)
        return { event, proof ->
            event.detail == event.safeDetail() && (matchesProof(signers.restricted, event, proof) ||
                (settings.includePaths && matchesProof(signers.visible, event, proof)))
        }
    }

    fun review(settings: AuditSettings): (AuditLog.Entry) -> AuditLog.Entry? {
        val signers = privacySigners(settings)
        return review@{ entry ->
            // Authenticate the original bytes before migration. Never hash an already restricted path again.
            val original = entry.event
            val restricted = matchesProof(signers.restricted, original, entry.proof)
            if (!restricted && !matchesProof(signers.visible, original, entry.proof)) return@review null
            val tighten = !restricted && !settings.includePaths
            val event = if (tighten) restrictAuditPaths(original) else original.withSafeDetail()
            if (!tighten && event == original) return@review entry
            val sign = if (restricted || tighten) signers.restricted else signers.visible
            AuditLog.Entry(event, checkNotNull(sign)(event))
        }
    }

    private data class PrivacySigners(
        val restricted: ((AuditEvent) -> String)? = null,
        val visible: ((AuditEvent) -> String)? = null,
    )

    private fun privacySigners(settings: AuditSettings): PrivacySigners {
        val key = readKey() ?: return PrivacySigners()
        return try {
            PrivacySigners(signer(settings.copy(includePaths = false), key), signer(settings.copy(includePaths = true), key))
        } catch (_: GeneralSecurityException) {
            throw IOException("Could not verify audit queue")
        }
    }

    private fun matchesProof(sign: ((AuditEvent) -> String)?, event: AuditEvent, proof: String?): Boolean =
        sign != null && proof != null &&
            MessageDigest.isEqual(sign(event).toByteArray(Charsets.UTF_8), proof.toByteArray(Charsets.UTF_8))

    fun proof(settings: AuditSettings, event: AuditEvent): String? = try {
        val key = readKey() ?: ByteArray(KEY_BYTES).also {
            SecureRandom().nextBytes(it)
            writeAtomically(keyFile, it)
        }
        signer(settings, key)(event)
    } catch (_: IOException) {
        null
    } catch (_: GeneralSecurityException) {
        null
    }

    private fun readKey(): ByteArray? = try {
        Files.newInputStream(keyFile.toPath()).use { input ->
            val bytes = ByteArray(KEY_BYTES + 1)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            if (count == KEY_BYTES) bytes.copyOf(KEY_BYTES) else null
        }
    } catch (_: NoSuchFileException) {
        null
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val folder = Files.createDirectories(checkNotNull(file.parentFile).toPath())
        val temporary = Files.createTempFile(folder, "provenance", ".tmp")
        try {
            temporary.toFile().outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            Files.move(temporary, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun signer(settings: AuditSettings, key: ByteArray): (AuditEvent) -> String {
        val identity = settings.identity
        val fields = JSONArray(settings.recipientFields() + listOf(
            settings.includePaths, identity.user, identity.email, identity.device, identity.serial, identity.platform,
        ))
        val policy = fields.toString().toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance(HMAC).apply { init(SecretKeySpec(key, HMAC)) }
        return { event ->
            mac.update(policy)
            mac.update(0)
            val proof = mac.doFinal(AuditCodec.toJson(event).toString().toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(proof)
        }
    }

    companion object {
        private const val HMAC = "HmacSHA256"
        private const val KEY_BYTES = 32
    }
}
