package phoneprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import phoneprint.ipp.Attr
import phoneprint.ipp.IppException
import phoneprint.ipp.Message
import phoneprint.ipp.Op
import phoneprint.ipp.Status
import phoneprint.ipp.Tag
import phoneprint.job.JobState
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.Random
import java.util.zip.GZIPOutputStream

/** Everything that goes wrong, by accident or on purpose. */
class TroubleTest {
    private fun page(pages: Int = 1) = Make.pwg(2480, 3508, pages = pages) { x, y -> (x * 31 + y * 17) and 255 }

    @Test fun cancelWhilePrintingLeavesThePrinterReadyForTheNextJob() = Rig().use { r ->
        r.link!!.paper = false
        r.print(page(3))
        r.await("printing") { r.job().state == JobState.PRINTING || r.job().state == JobState.STOPPED }
        assertEquals(Status.OK, r.send(r.request(Op.CANCEL_JOB, Attr("job-id", Tag.INTEGER, 1))).code)
        r.link.paper = true
        assertEquals(JobState.CANCELLED, r.finished().state)
        val left = readPcl(r.link.bytes)
        assertEquals("the started page is complete", 1, left.size)
        assertTrue("the rest of it is white", left[0].drop(2500).none { row -> row.any { it } })
        val before = r.link.bytes.size
        r.print(page()); assertEquals(JobState.DONE, r.finished(2).state)
        assertEquals(1, readPcl(r.link.bytes.copyOfRange(before, r.link.bytes.size)).size)
        assertEquals(0, r.files())
    }

    @Test fun cancelWithNoPaperGivesUpAndResetsThePrinter() = Rig().use { r ->
        r.link!!.paper = false
        r.print(page())
        r.await("out of paper") { r.job().state == JobState.STOPPED }
        assertTrue(r.job().message.contains("out of paper"))
        val state = r.send(r.request(Op.GET_PRINTER_ATTRIBUTES)).group(Tag.PRINTER)!!
        assertEquals("media-empty-error", state["printer-state-reasons"]!!.string)
        r.server.queue.cancel(r.job())
        assertEquals(JobState.CANCELLED, r.finished().state)
        assertEquals(1, r.link.resets)
    }

    @Test fun paperRunsOutAndComesBack() = Rig().use { r ->
        r.link!!.paper = false
        r.print(page())
        r.await("out of paper") { r.job().state == JobState.STOPPED }
        r.link.paper = true
        assertEquals(JobState.DONE, r.finished().state)
        assertEquals(1, readPcl(r.link.bytes).size)
    }

    @Test fun theScreenHearsThatPaperWasAlreadyGone() = Rig().use { r ->
        r.link!!.paper = false
        r.await("the empty tray to be noticed") { r.server.queue.status?.paperOut == true }
        r.print(page())
        r.await("the screen to know") { r.shown == listOf(JobState.STOPPED) }
        r.link.paper = true
        r.finished()
        r.await("the screen to know the end") { r.shown == listOf(JobState.DONE) }
    }

    @Test fun unpluggedHalfWay() = Rig(link = FakeLink().apply { unplugAt = 100_000 }).use { r ->
        r.print(page())
        val job = r.finished()
        assertEquals(JobState.FAILED, job.state)
        assertTrue(job.message.contains("unplugged"))
        assertEquals(0, r.files())
        r.server.disconnect()
        r.print(page()); Thread.sleep(50)
        assertEquals("the next job waits for the printer", JobState.WAITING, r.job(2).state)
        val again = FakeLink(); r.server.connect(again)
        assertEquals(JobState.DONE, r.finished(2).state)
        assertEquals(1, readPcl(again.bytes).size)
    }

    @Test fun unsupportedPrinterIsSentNothing() = Rig(link = FakeLink("MFG:Canon;MDL:LBP2900;CMD:CAPT;")).use { r ->
        assertEquals(Status.NOT_ACCEPTING, r.print(page()).code)
        assertEquals(5, r.send(r.request(Op.GET_PRINTER_ATTRIBUTES)).group(Tag.PRINTER)!!["printer-state"]!!.int)
        assertEquals(0, r.link!!.bytes.size)
    }

    @Test fun brokenDocumentsAreRefusedAndForgotten() = Rig().use { r ->
        assertEquals(Status.FORMAT_NOT_SUPPORTED, r.print("hello printer".toByteArray()).code)
        assertEquals(Status.BAD_REQUEST, r.print(ByteArray(0)).code)
        val bad = listOf(
            "cut short" to page().copyOf(60_000),
            "no pixels" to "RaS2".toByteArray() + Make.pwgHeader(2480, 3508, 300, 1),
            "only the first word" to "RaS2".toByteArray(),
            "impossible size" to "RaS2".toByteArray() + Make.pwgHeader(2_000_000_000, 2_000_000_000, 300, 3),
            "negative size" to "RaS2".toByteArray() + Make.pwgHeader(-5, -5, 300, 1),
            "zero dpi" to "RaS2".toByteArray() + Make.pwgHeader(100, 100, 0, 1),
            "line length that does not fit" to "RaS2".toByteArray() + Make.pwgHeader(100, 100, 300, 1, lineBytes = 7),
            "odd colours" to "RaS2".toByteArray() + Make.pwgHeader(100, 100, 300, 1, space = 60),
            "a run past the end of the line" to "RaS2".toByteArray() + Make.pwgHeader(10, 10, 300, 1) + byteArrayOf(0, 127, 0),
            "empty apple" to "UNIRAST\u0000".toByteArray() + ByteArray(4),
            "damaged pdf" to "%PDF-1.4 x".toByteArray(),
        )
        bad.forEachIndexed { i, (name, doc) ->
            r.print(doc)
            val j = r.finished(i + 3)
            assertEquals(name, JobState.FAILED, j.state)
            assertTrue("$name has a message", j.message.length > 10)
        }
        assertEquals(0, r.files())
        r.print(page()); assertEquals("still works", JobState.DONE, r.finished(bad.size + 3).state)
    }

    @Test fun aBrokenPageIsFinishedWhiteSoThePrinterIsNotLeftWaiting() = Rig().use { r ->
        r.print(page(2).let { it.copyOf(it.size * 3 / 4) })
        assertEquals(JobState.FAILED, r.finished().state)
        val sent = r.link!!.bytes
        assertEquals(2, readPcl(sent).size)
        assertTrue(String(sent, Charsets.ISO_8859_1).endsWith("\u001bE\u001b%-12345X"))
    }

    @Test fun compressionBombStopsAtTheLimit() = Rig({ it.copy(maxMegabytes = 1) }).use { r ->
        val bomb = ByteArrayOutputStream().also { GZIPOutputStream(it).use { z -> val zero = ByteArray(1 shl 20); z.write("RaS2".toByteArray()); repeat(300) { z.write(zero) } } }.toByteArray()
        val answer = r.send(r.request(Op.PRINT_JOB, Attr("compression", Tag.KEYWORD, "gzip")), bomb)
        assertEquals(Status.ENTITY_TOO_LARGE, answer.code)
        assertEquals(0, r.files())
        assertEquals(Status.ENTITY_TOO_LARGE, r.print(Make.pwg(2480, 3508) { _, _ -> 0 } + ByteArray(2 shl 20)).code)
    }

    @Test fun endlessPagesStop() = Rig().use { r ->
        // A 10 by 10 page takes a few bytes. Thousands of them would use all the paper.
        val one = Make.pwg(100, 100) { _, _ -> 255 }
        val head = one.copyOf(4); val body = one.copyOfRange(4, one.size)
        val out = ByteArrayOutputStream(); out.write(head); repeat(600) { out.write(body) }
        r.link!!.unplugAt = Int.MAX_VALUE
        r.print(out.toByteArray())
        r.await("a stop", 60_000) { r.job().state.finished }
        assertEquals(JobState.FAILED, r.job().state)
        assertTrue(r.job().message.contains("500 pages"))
    }

    @Test fun tooManyJobsFromOneDevice() = Rig(link = null).use { r ->
        val codes = List(12) { r.print(page()).code }
        assertEquals(10, codes.count { it == Status.OK })
        assertEquals(2, codes.count { it == Status.BUSY })
    }

    @Test fun randomBytesNeverBreakTheMessageReader() {
        val random = Random(4)
        Rig().use { r ->
            val good = r.request(Op.PRINT_JOB, job = listOf(Attr("media-col", Tag.BEGIN_COLLECTION, phoneprint.ipp.Collection(listOf(Attr("media-source", Tag.KEYWORD, "auto")))))).encode()
            repeat(20_000) {
                val b = good.copyOf(); repeat(1 + random.nextInt(6)) { b[random.nextInt(b.size)] = random.nextInt(256).toByte() }
                try { Message.decode(b.copyOf(1 + random.nextInt(b.size)).inputStream()) } catch (e: IppException) { }
            }
            repeat(200) {
                val b = good.copyOf(); repeat(1 + random.nextInt(4)) { b[8 + random.nextInt(b.size - 8)] = random.nextInt(256).toByte() }
                assertEquals(200, r.post(b).first)
            }
            // Boxes inside boxes, without end.
            val deep = good.copyOf(8) + byteArrayOf(1) + ByteArray(5 * 50_000) { i -> when (i % 5) { 0 -> 0x34; else -> 0 } }
            assertNotEquals(Status.OK, Message.decode(r.post(deep).second.inputStream()).code)
        }
    }

    @Test fun randomDamageToDocumentsNeverHangsOrCrashes() {
        val random = Random(9)
        val docs = listOf(Make.pwg(300, 200, channels = 3, pages = 2) { x, y -> x * y }, Make.urf(300, 200, pages = 2) { x, y -> x + y })
        repeat(3000) { i ->
            val d = docs[i % 2].copyOf()
            repeat(1 + random.nextInt(5)) { d[random.nextInt(d.size)] = random.nextInt(256).toByte() }
            try {
                val source = if (i % 2 == 0) phoneprint.raster.PwgReader(d.inputStream()) else phoneprint.raster.UrfReader(d.inputStream())
                while (true) { val p = source.next() ?: break; val row = ByteArray(p.stride); repeat(minOf(p.height, 400)) { p.read(row) } }
            } catch (e: phoneprint.raster.DocumentException) { }
        }
    }

    @Test fun askModeHoldsStrangersUntilAllowed() {
        val config = { c: ServerConfig -> c.copy(access = Access.ASK) }
        Rig(config).use { r ->
            // Our own address is always allowed, so pretend to be another device.
            val q = r.server.queue
            r.server.submit("photo", "Ben", "192.168.7.7", phoneprint.job.JobOptions(), page().inputStream())
            assertEquals("Ben", r.asked.poll())
            assertEquals(JobState.HELD, q.list().single().state)
            assertEquals(0, r.link!!.bytes.size)
            r.server.allow("192.168.7.7")
            assertEquals(JobState.DONE, r.finished().state)
            r.server.submit("photo", "Ben", "192.168.7.7", phoneprint.job.JobOptions(), page().inputStream())
            assertEquals(JobState.DONE, r.finished(2).state)
            r.server.submit("photo", "Eve", "192.168.7.8", phoneprint.job.JobOptions(), page().inputStream())
            r.server.refuse("192.168.7.8")
            assertEquals(JobState.CANCELLED, r.finished(3).state)
        }
    }

    @Test fun otherPeoplesJobsArePrivateAndSafe() = Rig(link = null).use { r ->
        r.server.submit("divorce papers", "Ben", "192.168.7.7", phoneprint.job.JobOptions(), page().inputStream())
        val j = r.send(r.request(Op.GET_JOB_ATTRIBUTES, Attr("job-id", Tag.INTEGER, 1))).group(Tag.JOB)!!
        assertEquals("Private", j["job-name"]!!.string)
        assertEquals("Private", j["job-originating-user-name"]!!.string)
        assertEquals(Status.FORBIDDEN, r.send(r.request(Op.CANCEL_JOB, Attr("job-id", Tag.INTEGER, 1))).code)
        r.send(r.request(Op.CANCEL_MY_JOBS))
        assertEquals(JobState.WAITING, r.job().state)
        assertTrue(!r.get("/status").second.contains("divorce"))
    }

    private fun raw(r: Rig, text: String, half: Boolean = false): String = Socket("127.0.0.1", r.url.substringAfterLast(':').toInt()).use { s ->
        s.soTimeout = 5000
        s.getOutputStream().write(text.toByteArray(Charsets.ISO_8859_1)); s.getOutputStream().flush()
        if (half) s.shutdownOutput()
        try { String(s.getInputStream().readBytes()) } catch (e: java.io.IOException) { "" }
    }

    @Test fun webPagesOfOthersCannotPrint() = Rig().use { r ->
        val ipp = r.request(Op.GET_PRINTER_ATTRIBUTES).encode()
        fun post(host: String, extra: String) = raw(r, "POST /ipp/print HTTP/1.1\r\nHost: $host\r\nContent-Type: application/ipp\r\n${extra}Connection: close\r\nContent-Length: ${ipp.size}\r\n\r\n" + String(ipp, Charsets.ISO_8859_1)).substringBefore("\r\n")
        assertTrue(post("192.168.1.5:8631", "").contains("200"))
        assertTrue(post("test-host.local:8631", "").contains("200"))
        assertTrue(post("[fe80::1]:8631", "").contains("200"))
        assertTrue("a rebound internet name", post("evil.example.com:8631", "").contains("403"))
        assertTrue("a name dressed up as an address", post("192.168.1.5.evil.com", "").contains("403"))
        assertTrue("a script on a web page", post("192.168.1.5:8631", "Origin: http://evil.example.com\r\n").contains("403"))
        val doc = page()
        val port = r.url.substringAfterLast(':')
        assertEquals(403, r.post(doc, mapOf("Content-Type" to "application/octet-stream"), "/print").first)
        val token = Regex("token = '(\\w+)'").find(r.get("/").second)!!.groupValues[1]
        assertEquals(200, r.post(doc, mapOf("X-Print-Token" to token, "Content-Type" to "application/octet-stream"), "/print?name=a%3Cb%3E.pwg").first)
        assertEquals(JobState.DONE, r.finished().state)
        assertTrue("names are escaped", !r.get("/status").second.contains("<b>"))
        assertTrue(port.toInt() > 0)
    }

    @Test fun rudeHttpClients() = Rig().use { r ->
        assertTrue(raw(r, "nonsense\r\n\r\n").contains("400"))
        assertTrue(raw(r, "GET / HTTP/1.1\r\n" + "X: y\r\n".repeat(1) + (1..80).joinToString("") { "H$it: v\r\n" } + "\r\n").contains("431"))
        raw(r, "GET /" + "a".repeat(100_000) + " HTTP/1.1\r\n\r\n")
        assertTrue(raw(r, "POST /ipp/print HTTP/1.1\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n").contains("400"))
        assertTrue(raw(r, "POST /ipp/print HTTP/1.1\r\nContent-Length: -5\r\n\r\n").contains("400"))
        raw(r, "POST /ipp/print HTTP/1.1\r\nContent-Type: application/ipp\r\nTransfer-Encoding: chunked\r\n\r\nzzzz\r\n")
        raw(r, "POST /ipp/print HTTP/1.1\r\nContent-Type: application/ipp\r\nContent-Length: 500\r\n\r\nshort", half = true)
        assertTrue(raw(r, "GET /../../etc/passwd HTTP/1.1\r\nConnection: close\r\n\r\n").contains("404"))
        // Opening lots of connections and saying nothing must not lock others out for long.
        val idle = List(40) { Socket("127.0.0.1", r.url.substringAfterLast(':').toInt()) }
        idle.forEach { it.close() }
        r.await("an answer") { try { r.get("/status").first == 200 } catch (e: java.io.IOException) { false } }
    }

    @Test fun lostConnectionWhileSending() = Rig().use { r ->
        val m = r.request(Op.PRINT_JOB).encode()
        raw(r, "POST /ipp/print HTTP/1.1\r\nContent-Type: application/ipp\r\nContent-Length: 9000000\r\n\r\n" + String(m, Charsets.ISO_8859_1) + "RaS2 and then nothing", half = true)
        r.await("a failed job") { r.server.queue.list().singleOrNull()?.state == JobState.FAILED }
        assertEquals(0, r.files())
        assertEquals(0, r.link!!.bytes.size)
    }
}
