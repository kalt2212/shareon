package app.shareon.core.audit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Persistent queue of events not yet delivered (one JSON object per line). Survives restarts and days without
 * network. Bounded: past [maxEvents] the oldest are dropped and counted in [dropped], so a collector that is down
 * for weeks cannot fill the device.
 */
class AuditLog(private val file: File, private val maxEvents: Int = 5000) {
    data class Entry(val event: AuditEvent, val proof: String?)

    enum class DiscardCause(val key: String) {
        RECIPIENT_CHANGED("recipient_changed"),
        AUDIT_DISABLED("audit_disabled"),
        UNVERIFIED("unverified"),
    }

    private data class Discards(
        val counts: Map<DiscardCause, Long> = emptyMap(),
        val operationId: String? = null,
        val recoveryId: String? = null,
    )
    private data class Queue(
        val entries: ArrayDeque<Entry> = ArrayDeque(),
        val invalidRows: Int = 0,
        val discards: Discards = Discards(),
    )
    private var cache: Queue? = null

    /** Events lost because the queue was full (reported to the SIEM with the next batch and to the MDM). */
    @get:Synchronized @set:Synchronized
    var dropped: Long
        get() = counter.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
        set(v) { counter.parentFile?.mkdirs(); counter.writeText(v.toString()) }
    private val counter = File(file.path + ".dropped")

    private fun queue(): Queue {
        cache?.let { return it }
        val entries = ArrayDeque<Entry>()
        var invalidRows = 0
        var discards = Discards()
        var firstLine = true
        if (file.isFile) file.forEachLine { line ->
            if (firstLine && line.startsWith(DISCARD_PREFIX)) {
                discards = parseDiscards(line.removePrefix(DISCARD_PREFIX))
            } else if (line.isNotBlank()) {
                val entry = parseLine(line)
                if (entry == null) invalidRows++ else entries.addLast(entry)
            }
            firstLine = false
        }
        return Queue(entries, invalidRows, discards).also { cache = it }
    }

    @Synchronized fun append(e: AuditEvent, proof: String? = null) {
        val entries = queue().entries
        val entry = Entry(e, proof)
        if (entries.size >= maxEvents) {
            val retained = (entries + entry).takeLast(maxEvents)
            rewrite(retained)
            dropped += entries.size + 1 - retained.size
        } else {
            try {
                file.parentFile?.mkdirs()
                // A previous interrupted append may have left an incomplete last line.
                file.appendText("\n" + encode(entry) + "\n")
                entries.addLast(entry)
            } catch (e: IOException) {
                cache = null
                throw e
            }
        }
    }

    @Synchronized fun discardCounts(): Map<DiscardCause, Long> = queue().discards.counts

    /**
     * Replaces the affected entries and commits their counts in the same file replacement.
     * A journal can replay the operation after a restart without counting it again.
     */
    @Synchronized
    fun reconcile(
        cause: DiscardCause,
        unwritten: Int = 0,
        operationId: String? = null,
        recoveryId: String? = null,
        review: (Entry) -> Entry?,
    ) {
        val current = queue()
        if (operationId != null && current.discards.operationId == operationId) return
        val retained = current.entries.mapNotNull(review)
        val count = current.entries.size + current.invalidRows - retained.size + unwritten
        if (operationId == null && count == 0 && current.entries.toList() == retained) return
        val counts = current.discards.counts.toMutableMap()
        if (count > 0) counts[cause] = (counts[cause] ?: 0L) + count
        rewrite(retained, Discards(counts.toMap(), operationId ?: current.discards.operationId,
            recoveryId ?: current.discards.recoveryId))
    }

    @Synchronized
    fun countRecoveryDiscards(recoveryId: String, count: Int) {
        if (queue().discards.recoveryId == recoveryId) return
        reconcile(DiscardCause.UNVERIFIED, unwritten = count, recoveryId = recoveryId) { it }
    }

    @Synchronized fun size(): Int = queue().entries.size

    @Synchronized fun peek(n: Int): List<AuditEvent> = queue().entries.take(n).map { it.event }

    @Synchronized internal fun peekEntries(n: Int): List<Entry> = queue().entries.take(n)

    @Synchronized fun recoverySize(): Int = queue().let { it.entries.size + it.invalidRows }

    @Synchronized fun containsEvent(id: String): Boolean = queue().entries.any { it.event.id == id }

    @Synchronized fun hasOnlyVerifiedEvents(verify: (AuditEvent, String) -> Boolean): Boolean {
        val q = queue()
        return q.invalidRows == 0 && q.entries.all { entry -> entry.proof?.let { verify(entry.event, it) } == true }
    }

    /** Removes the events delivered (the first ones, by id: anything appended meanwhile stays). */
    @Synchronized fun remove(delivered: Collection<AuditEvent>) {
        val ids = delivered.map { it.id }.toHashSet()
        val entries = queue().entries
        val retained = entries.filterNot { it.event.id in ids }
        if (retained.size != entries.size) rewrite(retained)
    }

    @Synchronized fun clear(preserveDropped: Boolean = false): Boolean = try {
        val discards = queue().discards
        if (discards == Discards()) {
            Files.deleteIfExists(file.toPath())
            cache = Queue()
        } else {
            rewrite(emptyList(), discards)
        }
        if (!preserveDropped) Files.deleteIfExists(counter.toPath())
        true
    } catch (_: IOException) {
        cache = null
        false
    }

    private fun rewrite(entries: Collection<Entry>, discards: Discards = queue().discards) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        try {
            tmp.outputStream().use { output ->
                val writer = output.bufferedWriter()
                if (discards != Discards()) {
                    writer.write(DISCARD_PREFIX + encodeDiscards(discards))
                    writer.newLine()
                }
                entries.forEach { writer.write(encode(it)); writer.newLine() }
                writer.flush()
                output.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            cache = Queue(ArrayDeque(entries), discards = discards)
        } catch (e: IOException) {
            cache = null
            throw e
        } finally {
            if (tmp.isFile) tmp.delete()
        }
    }

    private fun encode(entry: Entry): String {
        val event = AuditCodec.toJson(entry.event)
        return entry.proof?.let { JsonObject(event + (LOCAL_PROOF to JsonPrimitive(it))).toString() } ?: event.toString()
    }

    private fun parseLine(line: String): Entry? = runCatching {
        val json = Json.parseToJsonElement(line) as? JsonObject ?: return@runCatching null
        val event = AuditCodec.fromJson(json) ?: return@runCatching null
        Entry(event, (json[LOCAL_PROOF] as? JsonPrimitive)?.contentOrNull)
    }.getOrNull()

    private fun encodeDiscards(discards: Discards) = JsonObject(buildMap {
        discards.operationId?.let { put("operation", JsonPrimitive(it)) }
        discards.recoveryId?.let { put("recovery", JsonPrimitive(it)) }
        discards.counts.forEach { (cause, count) -> put(cause.key, JsonPrimitive(count)) }
    }).toString()

    private fun parseDiscards(raw: String): Discards {
        val data = runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull()
            ?: throw IOException("Could not read audit discard counts")
        val counts = DiscardCause.entries.mapNotNull { cause ->
            (data[cause.key] as? JsonPrimitive)?.longOrNull?.let { cause to it }
        }.toMap()
        return Discards(counts, (data["operation"] as? JsonPrimitive)?.contentOrNull,
            (data["recovery"] as? JsonPrimitive)?.contentOrNull)
    }

    private companion object {
        const val DISCARD_PREFIX = "#audit-discards "
        const val LOCAL_PROOF = "_queue_proof"
    }
}
