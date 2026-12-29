package phoneprint.mdns

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** One network connection to announce on. */
data class Link(val nic: NetworkInterface, val addresses: List<InetAddress>)

/**
 * Announces the printer on the local network (mDNS and DNS-SD, RFC 6762 and 6763).
 *
 * Android has its own service for this, but before Android 13 it cannot announce the extra "_universal"
 * label, and iPhones only show printers that have it.
 */
class Responder(
    private val links: () -> List<Link>,
    private val hostLabel: String,
    private val port: Int,
    private val wantedName: String,
    private val txt: () -> List<Pair<String, String>>,
    private val onName: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    /** Questions from outside the home network get no answer. */
    private val near: (InetAddress) -> Boolean = { true },
) {
    private val service = listOf("_ipp", "_tcp", "local")
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "mdns-timer").apply { isDaemon = true } }
    private val random = Random()
    private var sockets = listOf<Socket>()
    @Volatile private var name = label(wantedName)
    @Volatile private var host = hostLabel
    @Volatile private var conflict = false
    @Volatile private var announced = false
    @Volatile private var closed = false
    private var attempt = 1

    /** The name as announced, which has a number added when another printer already uses it. */
    val instance: String get() = name
    val hostName: String get() = "$host.local"

    private inner class Socket(val link: Link, val v6: Boolean) {
        val group: InetAddress = InetAddress.getByName(if (v6) "ff02::fb" else "224.0.0.251")
        val socket = MulticastSocket(null).apply {
            reuseAddress = true
            bind(InetSocketAddress(if (v6) InetAddress.getByName("::") else InetAddress.getByName("0.0.0.0"), PORT))
            networkInterface = link.nic
            timeToLive = 255
            joinGroup(InetSocketAddress(group, PORT), link.nic)
        }

        fun send(p: Packet, to: InetSocketAddress = InetSocketAddress(group, PORT)) {
            val b = p.encode()
            try { socket.send(DatagramPacket(b, b.size, to)) } catch (e: IOException) { if (!closed) log("mdns send: $e") }
        }

        fun listen() = Thread({
            val buffer = ByteArray(9000)
            while (!socket.isClosed) {
                val p = DatagramPacket(buffer, buffer.size)
                try { socket.receive(p) } catch (e: IOException) { if (socket.isClosed || closed) break; Thread.sleep(200); continue }
                if (!near(p.address)) continue
                try { receive(this, Packet.decode(p.data, p.length), p.socketAddress as InetSocketAddress) } catch (e: IOException) { } catch (e: RuntimeException) { log("mdns: $e") }
            }
        }, "mdns").apply { isDaemon = true }.start()
    }

    fun start() {
        val list = ArrayList<Socket>()
        for (l in links()) for (v6 in listOf(false, true)) {
            if (l.addresses.none { (it is Inet6Address) == v6 }) continue
            try { list += Socket(l, v6) } catch (e: IOException) { log("mdns on ${l.nic.name} v6=$v6: $e") } catch (e: RuntimeException) { log("mdns on ${l.nic.name}: $e") }
        }
        sockets = list
        list.forEach { it.listen() }
        probe(0)
    }

    /** Says goodbye, so the printer disappears from lists at once. */
    fun stop() {
        if (closed) return
        val bye = Thread {
            if (announced) sockets.forEach { s -> s.send(answer(records(s.link).map { it.withTtl(0) })) }
            closed = true
            sockets.forEach { it.socket.close() }
        }
        timer.shutdownNow()
        // Android does not allow network use on the main thread.
        bye.start(); bye.join(1000)
    }

    /** Announces again, after something in the description changed. */
    fun refresh() { if (announced) later(0) { announce(1) } }

    private fun later(ms: Long, block: () -> Unit) {
        try { timer.schedule({ try { block() } catch (e: RuntimeException) { log("mdns: $e") } }, ms, TimeUnit.MILLISECONDS) } catch (e: RejectedExecutionException) { }
    }

    /** Asks three times whether our names are taken, as the standard requires, then announces. */
    private fun probe(step: Int) {
        if (closed) return
        if (conflict) {
            conflict = false
            attempt++
            name = label(wantedName, " ($attempt)")
            host = "$hostLabel-$attempt"
            return later(if (attempt > 10) 5000 else 250) { probe(0) }
        }
        if (step == 3) { announced = true; onName(name); return announce(3) }
        sockets.forEach { s ->
            val mine = records(s.link).filter { it.unique }
            s.send(Packet(0, 0, listOf(Question(listOf(name) + service, Dns.ANY, step == 0), Question(listOf(host, "local"), Dns.ANY, step == 0)), emptyList(), authority = mine))
        }
        later(250) { probe(step + 1) }
    }

    private fun announce(times: Int) {
        if (closed || !announced) return
        sockets.forEach { it.send(answer(records(it.link))) }
        if (times > 1) later(1000L shl (3 - times)) { announce(times - 1) }
    }

    private fun answer(records: List<Record>, extra: List<Record> = emptyList(), id: Int = 0, questions: List<Question> = emptyList()) = Packet(id, 0x8400, questions, records, extra = extra)

    private fun records(link: Link): List<Record> {
        val full = listOf(name) + service
        val hostName = listOf(host, "local")
        val target = Packet.plainName(full)
        fun pointer(vararg labels: String) = Record(labels.toList(), Dns.PTR, 4500, false, target)
        val srv = ByteArrayOutputStream().apply { write(byteArrayOf(0, 0, 0, 0, (port shr 8).toByte(), port.toByte())); write(Packet.plainName(hostName)) }.toByteArray()
        val text = ByteArrayOutputStream().apply {
            txt().forEach { (k, v) -> val b = "$k=$v".toByteArray().let { if (it.size > 255) it.copyOf(255) else it }; write(b.size); write(b) }
        }.toByteArray()
        return listOf(
            pointer("_ipp", "_tcp", "local"),
            pointer("_universal", "_sub", "_ipp", "_tcp", "local"),
            pointer("_print", "_sub", "_ipp", "_tcp", "local"),
            Record(listOf("_services", "_dns-sd", "_udp", "local"), Dns.PTR, 4500, false, Packet.plainName(service)),
            Record(full, Dns.SRV, 120, true, srv),
            Record(full, Dns.TXT, 4500, true, text),
        ) + link.addresses.map { Record(hostName, if (it is Inet4Address) Dns.A else Dns.AAAA, 120, true, it.address) }
    }

    /** "I have these types and no others", so clients do not wait for an IPv6 address that will never come. */
    private fun nsec(link: Link): Record {
        val types = link.addresses.map { if (it is Inet4Address) Dns.A else Dns.AAAA }.toSet()
        val bits = ByteArray(types.max() / 8 + 1)
        types.forEach { bits[it / 8] = (bits[it / 8].toInt() or (0x80 ushr (it % 8))).toByte() }
        val hostName = listOf(host, "local")
        return Record(hostName, Dns.NSEC, 120, true, Packet.plainName(hostName) + byteArrayOf(0, bits.size.toByte()) + bits)
    }

    private fun receive(on: Socket, p: Packet, from: InetSocketAddress) {
        if (closed) return
        val mine = records(on.link)
        if (!p.isQuery) {
            // Someone else answering for our name means it is taken. Our own packets come back too, and match.
            if (from.port != PORT) return
            val taken = (p.answers + p.extra).any { r ->
                r.ttl > 0 && r.type != Dns.NSEC && r.type != Dns.PTR && mine.any { it.unique && it.type == r.type && Dns.same(it.name, r.name) } && ours().none { it.matches(r) }
            }
            if (taken) {
                if (announced) { announced = false; conflict = true; later(0) { probe(0) } } else conflict = true
            }
            return
        }
        if (!announced) {
            // Two printers asking for the same name at the same moment: the later data in byte order keeps it.
            val theirs = p.authority.filter { r -> mine.any { it.unique && Dns.same(it.name, r.name) } }
            if (theirs.isNotEmpty() && theirs.any { t -> ours().none { it.matches(t) } } && lower(mine, theirs)) conflict = true
            return
        }
        val answers = LinkedHashSet<Record>()
        var direct = false
        for (q in p.questions) {
            val hits = mine.filter { (q.type == it.type || q.type == Dns.ANY) && Dns.same(it.name, q.name) }
            if (hits.isNotEmpty()) { answers += hits; if (q.unicast) direct = true }
            else if (mine.any { it.unique && Dns.same(it.name, q.name) } && Dns.same(q.name, listOf(host, "local"))) answers += nsec(on.link)
        }
        // Clients list what they already know, so that we do not repeat it.
        answers.removeAll { a -> p.answers.any { it.matches(a) && it.ttl >= a.ttl / 2 } }
        if (answers.isEmpty()) return
        val extra = if (answers.any { it.type == Dns.PTR && it.data.contentEquals(Packet.plainName(listOf(name) + service)) }) mine.filter { it.unique && it !in answers }
        else if (answers.any { it.type == Dns.SRV }) mine.filter { (it.type == Dns.A || it.type == Dns.AAAA) && it !in answers } else emptyList()
        if (from.port != PORT) {
            // A simple client that is not a full mDNS speaker: answer it like an ordinary DNS server would.
            return on.send(answer(answers.map { Record(it.name, it.type, minOf(it.ttl, 10), false, it.data) }, extra.map { Record(it.name, it.type, minOf(it.ttl, 10), false, it.data) }, p.id, p.questions), from)
        }
        val packet = answer(answers.toList(), extra)
        if (direct) on.send(packet, from)
        // Shared names are answered after a short random wait, so that many printers do not talk at once.
        else later(if (answers.all { it.unique }) 0 else 20L + random.nextInt(100)) { on.send(packet) }
    }

    private fun ours() = sockets.flatMap { records(it.link) }

    private fun lower(mine: List<Record>, theirs: List<Record>): Boolean {
        fun key(r: Record) = byteArrayOf((r.type shr 8).toByte(), r.type.toByte()) + r.data
        fun compare(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) { val d = (a[i].toInt() and 255) - (b[i].toInt() and 255); if (d != 0) return d }
            return a.size - b.size
        }
        val a = mine.filter { m -> m.unique && theirs.any { Dns.same(it.name, m.name) } }.map(::key).sortedWith(::compare)
        val b = theirs.map(::key).sortedWith(::compare)
        for (i in 0 until minOf(a.size, b.size)) { val d = compare(a[i], b[i]); if (d != 0) return d < 0 }
        return a.size < b.size
    }

    companion object {
        private const val PORT = 5353

        /** A name may take 63 bytes. Longer ones are cut between letters. */
        internal fun label(name: String, end: String = ""): String {
            var s = name.trim().ifEmpty { "Printer" }
            while ((s + end).toByteArray().size > 63) s = s.dropLast(if (s.length > 1 && s[s.length - 2].isHighSurrogate()) 2 else 1)
            return s.trimEnd() + end
        }
    }
}
