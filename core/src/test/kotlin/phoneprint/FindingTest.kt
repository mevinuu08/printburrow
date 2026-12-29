package phoneprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import phoneprint.device.DeviceId
import phoneprint.device.Identify
import phoneprint.device.Support
import phoneprint.driver.Language
import phoneprint.mdns.Dns
import phoneprint.mdns.Link
import phoneprint.mdns.Packet
import phoneprint.mdns.Question
import phoneprint.mdns.Record
import phoneprint.mdns.Responder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/** Knowing the printer, and being found by others. */
class FindingTest {
    private fun check(mfg: String, mdl: String, cmd: String) = Identify.check(DeviceId("MFG:$mfg;MDL:$mdl;CMD:$cmd;CLS:PRINTER;"))

    @Test fun printersThatWork() {
        for ((id, language) in listOf(
            Triple("Hewlett-Packard", "HP LaserJet 4000 Series", "PJL,MLC,PCL,PCLXL,POSTSCRIPT") to Language.PCL5,
            Triple("Brother", "HL-5240 series", "PJL,PCL,PCLXL") to Language.PCL5,
            Triple("Samsung", "CLP-550", "PCL5Ce,PCL6,GDI,POSTSCRIPT") to Language.PCLXL,
            Triple("Xerox", "WorkCentre C2424", "Adobe PostScript 3, PCL") to Language.PCL5,
            Triple("KYOCERA MITA", "FS-1010", "PCLXL,PostScript Emulation,PCL5E,PJL") to Language.PCL5,
            Triple("Brother", "HL-2030 series", "PJL,HBP") to Language.BROTHER,
            Triple("EPSON", "TM-T20", "ESC/POS") to Language.ESCPOS,
        )) {
            val v = check(id.first, id.second, id.third)
            assertEquals(id.second, Support.YES, v.support)
            assertEquals(id.second, language, v.language)
        }
    }

    @Test fun printersWithPrivateLanguagesAreRefusedByName() {
        for ((id, word) in listOf(Triple("Canon", "LBP2900", "CAPT") to "CAPT", Triple("Samsung", "ML-1610", "GDI") to "GDI", Triple("Zebra", "GK420d", "ZPL") to "label")) {
            val v = check(id.first, id.second, id.third)
            assertEquals(id.second, Support.NO, v.support)
            assertTrue(v.message, v.message.contains(word) && v.languages.isEmpty())
        }
        assertEquals("one nobody has heard of", Support.NO, check("Acme", "X", "QQZZ").support)
        assertEquals("only small talk, no page language", Support.UNKNOWN, check("Lexmark", "E120", "NPAP,PJL").support)
        assertEquals(Support.UNKNOWN, Identify.check(DeviceId("")).support)
        assertEquals(Support.MAYBE, check("HP", "Deskjet 5650", "MLC,PCL,PML").support)
    }

    @Test fun deviceIdsWithBadLengthsAndLetters() {
        val text = "MFG:HP;MDL:hp LaserJet 1300;CMD:PCL,PJL;"
        for (b in listOf(byteArrayOf(0, 42) + text.toByteArray(), byteArrayOf(42, 0) + text.toByteArray(), text.toByteArray(), byteArrayOf(0, 42) + text.toByteArray() + ByteArray(50))) {
            assertEquals("HP LaserJet 1300", DeviceId.fromUsb(b).name)
        }
        assertEquals("", DeviceId.fromUsb(ByteArray(0)).name)
        assertEquals("ab", DeviceId("MDL:a\u0007b;").name)
    }

    @Test fun longNamesAreCutToWhatTheNetworkAllows() {
        assertEquals("Printer", Responder.label("  "))
        val s = Responder.label("\uD83C\uDF3F".repeat(40), " (2)")
        assertTrue(s.toByteArray().size <= 63 && s.endsWith("\uDF3F (2)"))
    }

    private val lo: NetworkInterface = NetworkInterface.getNetworkInterfaces().toList().first { it.isLoopback }
    private fun responder(name: String, onName: (String) -> Unit) =
        Responder({ listOf(Link(lo, listOf(InetAddress.getByName("127.0.0.1")))) }, "test-" + name.filter { it.isLetter() }.lowercase(), 8631, name, { listOf("rp" to "ipp/print", "URF" to "W8") }, onName)

    @Test fun answersAPlainQuestionWithEverythingAnIphoneNeeds() {
        val named = java.util.concurrent.LinkedBlockingQueue<String>()
        val r = responder("Leaf ${System.nanoTime()}") { named += it }
        r.start()
        try {
            val name = named.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { s ->
                s.soTimeout = 3000
                val q = Packet(77, 0, listOf(Question(listOf("_universal", "_sub", "_ipp", "_tcp", "local"), Dns.PTR, false)), emptyList()).encode()
                s.send(DatagramPacket(q, q.size, InetSocketAddress("224.0.0.251", 5353)))
                val b = DatagramPacket(ByteArray(9000), 9000)
                while (true) {
                    s.receive(b)
                    val p = Packet.decode(b.data, b.length)
                    if (p.answers.none { it.data.contentEquals(Packet.plainName(listOf(name, "_ipp", "_tcp", "local"))) }) continue // Another one on this computer.
                    assertEquals(77, p.id)
                    assertEquals(setOf(Dns.SRV, Dns.TXT, Dns.A), p.extra.map { it.type }.toSet())
                    break
                }
            }
        } finally { r.stop() }
    }

    @Test fun twoPrintersWithOneNameGetDifferentNames() {
        val wanted = "Twin ${System.nanoTime()}"
        val first = java.util.concurrent.LinkedBlockingQueue<String>(); val second = java.util.concurrent.LinkedBlockingQueue<String>()
        val a = responder(wanted) { first += it }; a.start()
        val other = Responder({ listOf(Link(lo, listOf(InetAddress.getByName("127.0.0.1")))) }, "test-other", 8632, wanted, { emptyList() }, { second += it })
        try {
            assertEquals(wanted, first.poll(5, java.util.concurrent.TimeUnit.SECONDS))
            other.start()
            assertEquals("$wanted (2)", second.poll(8, java.util.concurrent.TimeUnit.SECONDS))
        } finally { a.stop(); other.stop() }
    }

    @Test fun renamingDoesNotCutOffADocumentThatIsArriving() = Rig().use { r ->
        val body = r.request(phoneprint.ipp.Op.PRINT_JOB).encode() + Make.pwg(2480, 3508) { x, _ -> x and 255 }
        java.net.Socket("127.0.0.1", r.url.substringAfterLast(':').toInt()).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write("POST /ipp/print HTTP/1.1\r\nHost: x.local\r\nContent-Type: application/ipp\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
            s.getOutputStream().write(body, 0, 5000); s.getOutputStream().flush()
            r.server.update(r.server.config.copy(name = "Renamed"))
            s.getOutputStream().write(body, 5000, body.size - 5000); s.getOutputStream().flush()
            assertTrue(String(s.getInputStream().readBytes()).startsWith("HTTP/1.1 200"))
        }
        r.await("the new name") { r.server.announcedName == "Renamed" }
        assertTrue(r.get("/").second.contains("Renamed"))
    }

    @Test fun damagedNetworkPacketsAreIgnored() {
        val good = Packet(1, 0x8400, emptyList(), listOf(Record(listOf("a", "local"), Dns.PTR, 10, false, Packet.plainName(listOf("b", "local"))))).encode()
        val random = java.util.Random(5)
        repeat(20_000) {
            val b = good.copyOf(1 + random.nextInt(good.size))
            repeat(3) { b[random.nextInt(b.size)] = random.nextInt().toByte() }
            try { Packet.decode(b, b.size) } catch (e: java.io.IOException) { }
        }
    }
}
