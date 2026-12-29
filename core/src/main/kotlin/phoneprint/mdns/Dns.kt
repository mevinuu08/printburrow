package phoneprint.mdns

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Just enough DNS to announce one printer (RFC 1035, RFC 6762). Names are lists of labels, so dots in a printer name are safe. */
internal object Dns {
    const val A = 1
    const val PTR = 12
    const val TXT = 16
    const val AAAA = 28
    const val SRV = 33
    const val NSEC = 47
    const val ANY = 255
    const val IN = 1
    const val TOP_BIT = 0x8000 // "Unique" in answers, "reply to me directly" in questions

    fun same(a: List<String>, b: List<String>) = a.size == b.size && a.indices.all { a[it].equals(b[it], ignoreCase = true) }
}

internal class Question(val name: List<String>, val type: Int, val unicast: Boolean)

internal class Record(val name: List<String>, val type: Int, val ttl: Int, val unique: Boolean, val data: ByteArray) {
    /** Same thing announced, whatever the time to live. */
    fun matches(o: Record) = type == o.type && Dns.same(name, o.name) && data.contentEquals(o.data)
    fun withTtl(t: Int) = Record(name, type, t, unique, data)
}

internal class Packet(val id: Int, val flags: Int, val questions: List<Question>, val answers: List<Record>, val authority: List<Record> = emptyList(), val extra: List<Record> = emptyList()) {
    val isQuery get() = flags and 0x8000 == 0

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream()
        val seen = HashMap<List<String>, Int>()
        fun u16(v: Int) { out.write(v shr 8); out.write(v) }
        fun name(n: List<String>) {
            for (i in n.indices) {
                val rest = n.subList(i, n.size).map { it.lowercase() }
                seen[rest]?.let { u16(0xc000 or it); return }
                if (out.size() < 0x3fff) seen[rest] = out.size()
                val b = n[i].toByteArray()
                out.write(b.size); out.write(b)
            }
            out.write(0)
        }
        u16(id); u16(flags); u16(questions.size); u16(answers.size); u16(authority.size); u16(extra.size)
        for (q in questions) { name(q.name); u16(q.type); u16(Dns.IN or if (q.unicast) Dns.TOP_BIT else 0) }
        for (r in answers + authority + extra) {
            name(r.name); u16(r.type); u16(Dns.IN or if (r.unique) Dns.TOP_BIT else 0)
            u16(r.ttl ushr 16); u16(r.ttl and 0xffff); u16(r.data.size); out.write(r.data)
        }
        return out.toByteArray()
    }

    companion object {
        fun plainName(n: List<String>): ByteArray {
            val out = ByteArrayOutputStream()
            for (l in n) { val b = l.toByteArray(); out.write(b.size); out.write(b) }
            out.write(0)
            return out.toByteArray()
        }

        fun decode(b: ByteArray, length: Int): Packet {
            var at = 0
            fun u8(): Int { if (at >= length) throw IOException("short packet"); return b[at++].toInt() and 255 }
            fun u16() = u8() shl 8 or u8()
            fun name(): List<String> {
                val labels = ArrayList<String>()
                var back = -1
                var jumps = 0
                while (true) {
                    val n = u8()
                    if (n == 0) break
                    if (n and 0xc0 == 0xc0) {
                        val to = n and 0x3f shl 8 or u8()
                        if (back < 0) back = at
                        if (++jumps > 20 || to >= length) throw IOException("bad name")
                        at = to
                        continue
                    }
                    if (n > 63 || at + n > length || labels.size > 40) throw IOException("bad name")
                    labels += String(b, at, n)
                    at += n
                }
                if (back >= 0) at = back
                return labels
            }
            val id = u16(); val flags = u16()
            val counts = IntArray(4) { u16() }
            if (counts.sum() > 400) throw IOException("too many records")
            val questions = List(counts[0]) { val n = name(); val t = u16(); val c = u16(); Question(n, t, c and Dns.TOP_BIT != 0) }
            fun records(count: Int) = List(count) {
                val n = name(); val t = u16(); val c = u16(); val ttl = u16() shl 16 or u16(); val size = u16()
                if (at + size > length) throw IOException("short packet")
                val end = at + size
                // Names inside the data may be shortened by pointing elsewhere, so they are written out in full.
                val data = when (t) {
                    Dns.PTR -> plainName(name())
                    Dns.SRV -> { val head = b.copyOfRange(at, minOf(at + 6, end)); at += 6; head + plainName(name()) }
                    else -> b.copyOfRange(at, end)
                }
                at = end
                Record(n, t, ttl, c and Dns.TOP_BIT != 0, data)
            }
            return Packet(id, flags, questions, records(counts[1]), records(counts[2]), records(counts[3]))
        }
    }
}
