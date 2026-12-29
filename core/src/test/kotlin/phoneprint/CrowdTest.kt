package phoneprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import phoneprint.http.HttpServer
import phoneprint.http.Response
import phoneprint.ipp.Attr
import phoneprint.ipp.Op
import phoneprint.ipp.Status
import phoneprint.ipp.Tag
import phoneprint.job.JobOptions
import phoneprint.job.JobState
import phoneprint.job.PrintQueue
import phoneprint.job.RefusedException
import phoneprint.mdns.Link
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/** One device, or one bad job, must not spoil the printer for the others. */
class CrowdTest {
    private fun page(pages: Int = 1) = Make.pwg(2480, 3508, pages = pages) { x, y -> (x * 31 + y * 17) and 255 }
    private fun refused(block: () -> Unit) = try { block(); fail("accepted") } catch (e: RefusedException) { }

    @Test fun strangersCannotFillTheQueue() = Rig({ it.copy(access = Access.ASK, allowedClients = mapOf("192.168.7.7" to System.currentTimeMillis())) }, link = null).use { r ->
        var held = 0
        for (device in 1..6) repeat(5) { try { r.server.submit("spam", "x", "fe80::$device", JobOptions(), page().inputStream()); held++ } catch (e: RefusedException) { } }
        assertEquals(PrintQueue.MAX_HELD, held)
        r.server.submit("letter", "Ben", "192.168.7.7", JobOptions(), page().inputStream())
        assertEquals(JobState.WAITING, r.server.queue.list().last().state)
        r.server.printTestPage()
        r.server.refuse("fe80::1")
        refused { r.server.submit("again", "x", "fe80::1", JobOptions(), page().inputStream()) }
    }

    @Test fun permissionEndsAfterAMonthWithoutUse() {
        val day = 24 * 3600_000L; val now = System.currentTimeMillis()
        Rig({ it.copy(access = Access.ASK, allowedClients = mapOf("192.168.7.7" to now - 29 * day, "192.168.7.8" to now - 31 * day)) }, link = null).use { r ->
            for (n in 7..8) r.server.submit("letter", "Ben", "192.168.7.$n", JobOptions(), page().inputStream())
            assertEquals(listOf(JobState.WAITING, JobState.HELD), r.server.queue.list().map { it.state })
            assertTrue("counted from the last use", r.server.config.allowedClients["192.168.7.7"]!! >= now)
        }
    }

    @Test fun badCompressionGetsAnAnswerAndLeavesNothingBehind() = Rig().use { r ->
        for (body in listOf(ByteArray(0), "this is not packed".toByteArray())) {
            val a = r.send(r.request(Op.PRINT_JOB, Attr("compression", Tag.KEYWORD, "gzip")), body)
            assertEquals(Status.BAD_REQUEST, a.code)
        }
        assertTrue(r.server.queue.list().all { it.state == JobState.FAILED })
        assertEquals(0, r.files())
    }

    @Test fun manyCopiesOfManyPagesStopSomewhere() = Rig().use { r ->
        val long = Make.pwg(8, 8, pages = 400) { _, _ -> 255 }
        r.print(long, Attr("copies", Tag.INTEGER, 99))
        r.await("the end", 30_000) { r.job().state.finished }
        assertEquals(JobState.FAILED, r.job().state)
        assertEquals(PrintQueue.MAX_SHEETS, r.job().pagesDone)
        r.print(page()); assertEquals(JobState.DONE, r.finished(2).state)
    }

    @Test fun aPrinterThatRefusesDataIsResetBeforeTheNextJob() {
        var broken = true
        val link = object : phoneprint.device.PrinterLink {
            val real = FakeLink(); override val id = real.id
            override fun write(data: ByteArray, length: Int, cancelled: () -> Boolean) { if (broken && real.bytes.size > 60_000) throw IOException("The printer does not accept data"); real.write(data, length, cancelled) }
            override fun status() = real.status(); override fun reset() = real.reset(); override fun close() {}
        }
        Rig(link = null).use { r ->
            r.server.connect(link)
            r.print(page()); assertEquals(JobState.FAILED, r.finished().state)
            assertEquals(1, link.real.resets)
            broken = false
            r.print(page()); assertEquals(JobState.DONE, r.finished(2).state)
            assertEquals(1, link.real.resets)
        }
    }

    @Test fun slowDevicesDoNotKeepAConnection() {
        val me = InetAddress.getByName("127.0.0.1")
        val big = ByteArray(40 shl 20)
        val server = HttpServer(0, { _, _ -> true }, { r -> r.body.readBytes(); Response(200, "text/plain", big) }).apply { headerSeconds = 1; answerSeconds = 1; bodySeconds = 1; start() }
        try {
            fun closedAfter(first: String, more: String?) {
                Socket(me, server.boundPort).use { s ->
                    s.soTimeout = 100; s.receiveBufferSize = 4096
                    s.getOutputStream().write(first.toByteArray())
                    val end = System.nanoTime() + 8_000_000_000L
                    while (System.nanoTime() < end) {
                        // One byte now and then, and never reading the answer.
                        try { if (more != null) { s.getOutputStream().write(more.toByteArray()); s.getOutputStream().flush() } else if (s.getInputStream().read(ByteArray(1)) < 0) return } catch (e: java.net.SocketTimeoutException) { } catch (e: IOException) { return }
                        Thread.sleep(200)
                    }
                    fail("still open: $first")
                }
            }
            closedAfter("GET / HTTP/1.1\r\nX: ", "a")
            closedAfter("POST / HTTP/1.1\r\nContent-Length: 100000\r\n\r\n", "a")
            closedAfter("GET / HTTP/1.1\r\n\r\n".repeat(3), "G")
        } finally { server.stop() }
    }

    @Test fun aNewAddressDoesNotDisturbADocumentThatIsArriving() {
        val port = ServerSocket(0).use { it.localPort }
        Rig({ it.copy(port = port) }).use { r ->
            val body = r.request(Op.PRINT_JOB).encode() + page()
            Socket("127.0.0.1", port).use { s ->
                s.soTimeout = 8000
                val o = s.getOutputStream()
                o.write("POST /ipp/print HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/ipp\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                o.write(body, 0, body.size / 2); o.flush()
                val lo = NetworkInterface.getByName("lo")
                r.server.goOnline(listOf(Link(lo, listOf(InetAddress.getByName("127.0.0.1")))))
                o.write(body, body.size / 2, body.size - body.size / 2); o.flush()
                assertTrue(String(s.getInputStream().readBytes(), Charsets.ISO_8859_1).startsWith("HTTP/1.1 200"))
            }
            assertEquals(JobState.DONE, r.finished().state)
        }
    }

    @Test fun ringingThePhoneOverAndOver() {
        var rings = 0
        val dir = java.nio.file.Files.createTempDirectory("ring").toFile()
        val s = PrintServer(dir, FakeRenderer, ServerConfig("x", "0f6a2c1e-7a54-4b7e-9d3c-5d1f0c2b8a01"), "h", object : PrintServer.Events { override fun identify(message: String) { rings++ } })
        val f = PrintServer::class.java.getDeclaredField("ipp"); f.isAccessible = true
        Rig(link = null).use { r -> repeat(20) { (f.get(s) as phoneprint.ipp.IppService).handle(r.request(Op.IDENTIFY_PRINTER).encode().inputStream(), "192.168.7.7", phoneprint.ipp.Origin("h", 1)) } }
        s.close(); dir.deleteRecursively()
        assertEquals(1, rings)
    }
}
