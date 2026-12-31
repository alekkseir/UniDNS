package io.github.alekkseir.unidns

import org.xbill.DNS.*
import org.xbill.DNS.Record
import java.util.LinkedHashMap

// Preserve case, flags and EDNS parameters. Only the transaction ID can differ.
internal class QuestionKey private constructor(private val data: ByteArray) {
    override fun equals(other: Any?) = other is QuestionKey && data.contentEquals(other.data)
    override fun hashCode() = data.contentHashCode()

    companion object {
        fun from(bytes: ByteArray, q: Message): QuestionKey? {
            val extra = q.getSection(Section.ADDITIONAL)
            if (extra.isNotEmpty() && (extra.size != 1 || q.opt?.options?.isEmpty() != true)) return null
            return QuestionKey(bytes.copyOfRange(2, bytes.size))
        }
    }
}

internal fun ByteArray.withId(query: ByteArray) = copyOf().also {
    it[0] = query[0]
    it[1] = query[1]
}

// Scoped to a single network and resolver configuration. Only cache simple
// positive address answers. Never rewrite signed replies, cookies or negative TTLs.
internal class AddressCache(private val limit: Int = 256) {
    private data class Entry(val wire: ByteArray, val saved: Long, val lifetime: Long)
    private val entries = LinkedHashMap<Pair<String, QuestionKey>, Entry>(16, .75f, true)

    @Synchronized fun put(host: String, key: QuestionKey, reply: Message, now: Long) {
        val records = reply.getSection(Section.ANSWER)
        val type = reply.question.type
        if (reply.rcode != Rcode.NOERROR || type != Type.A && type != Type.AAAA ||
            records.none { it.type == type } || records.any { it.type != type && it.type != Type.CNAME } ||
            reply.header.getCount(Section.AUTHORITY) != 0 ||
            reply.header.getCount(Section.ADDITIONAL) != 0 && (reply.header.getCount(Section.ADDITIONAL) != 1 ||
                reply.opt?.options?.isEmpty() != true)) return
        val ttl = minOf(records.minOf { it.ttl }, 300L)
        if (ttl == 0L) return
        entries[host to key] = Entry(reply.toWire(), now, ttl * 1000)
        if (entries.size > limit) entries.remove(entries.keys.first())
    }

    @Synchronized fun get(host: String, key: QuestionKey, id: Int, now: Long): ByteArray? {
        val item = entries[host to key] ?: return null
        val age = now - item.saved
        if (age !in 0 until item.lifetime) {
            entries.remove(host to key)
            return null
        }
        val reply = Message(item.wire)
        reply.header.id = id
        val answers = reply.getSection(Section.ANSWER).toList()
        reply.removeAllRecords(Section.ANSWER)
        for (r in answers) {
            val ttl = (r.ttl * 1000 - age) / 1000
            reply.addRecord(Record.newRecord(r.name, r.type, r.dClass, ttl, r.rdataToWireCanonical()), Section.ANSWER)
        }
        return reply.toWire()
    }
}

// One bounded FIFO for distinct exchanges. Duplicate packets share the result,
// but retain their own source port and transaction ID. No waiting worker per packet.
internal class QueryBuffer(private val capacity: Int = 112, private val maxPackets: Int = 256) {
    class Batch(val key: QuestionKey?, val first: Packet, val q: Message, val start: Long) {
        internal val packets = mutableListOf(first)
    }
    enum class Offer { ACCEPTED, MERGED, FULL }
    private val pending = ArrayDeque<Batch>()
    private val inflight = mutableMapOf<QuestionKey, Batch>()
    private var packets = 0
    private var running = 0

    @Synchronized fun offer(packet: Packet, q: Message, now: Long): Offer {
        if (packets >= maxPackets) return Offer.FULL
        val key = QuestionKey.from(packet.query, q)
        val current = key?.let { inflight[it] }
        if (current != null) {
            current.packets.add(packet)
            packets++
            return Offer.MERGED
        }
        if (running + pending.size >= capacity) return Offer.FULL
        val batch = Batch(key, packet, q, now)
        if (key != null) inflight[key] = batch
        pending.addLast(batch)
        packets++
        return Offer.ACCEPTED
    }

    @Synchronized fun take(limit: Int): Batch? {
        if (running >= limit || pending.isEmpty()) return null
        running++
        return pending.removeFirst()
    }

    @Synchronized fun finish(batch: Batch): List<Packet> {
        running--
        if (batch.key != null) inflight.remove(batch.key)
        packets -= batch.packets.size
        return batch.packets
    }
}
