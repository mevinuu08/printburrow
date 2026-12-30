package phoneprint

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import phoneprint.driver.Language
import phoneprint.ipp.Op
import phoneprint.job.JobOptions
import phoneprint.job.JobState
import phoneprint.raster.DocumentException
import phoneprint.raster.PwgReader
import phoneprint.raster.UrfReader
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Long documents are printed while they arrive. */
class ArrivalTest {
    /** A document that comes in pieces, when the test says so. */
    private class Slow : InputStream() {
        private val pieces = LinkedBlockingQueue<ByteArray>()
        private var now = ByteArray(0)
        private var at = 0
        fun give(b: ByteArray) { if (b.isNotEmpty()) pieces.put(b) }
        fun end() = pieces.put(END)
        fun breakOff() = pieces.put(BROKEN)
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at == now.size && now !== END && now !== BROKEN) { now = pieces.take(); at = 0 }
            if (now === END) return -1
            if (now === BROKEN) throw IOException("Connection reset")
            val n = minOf(len, now.size - at)
            System.arraycopy(now, at, b, off, n); at += n
            return n
        }
        companion object { val END = ByteArray(0); val BROKEN = ByteArray(0) }
    }

    private val picture = { x: Int, y: Int -> if (x / 40 % 3 == 0 && y / 60 % 2 == 0) x * 7 and 255 else 255 }
    private val one = Make.pwg(1240, 1754, 150, pixel = picture)
    /** The first [n] pages, and then a piece of the next. */
    private val head = one.copyOf(4)
    private val page = one.copyOfRange(4, one.size)

    private fun Rig.arrive(options: JobOptions = JobOptions(), client: String = "127.0.0.1"): Slow = Slow().also { s ->
        val before = server.queue.list().size
        thread(isDaemon = true) { try { server.submit("report", "Ann", client, options, s) } catch (e: IOException) { } }
        await("the job") { server.queue.list().size > before }
    }
    private fun starts(r: Rig) = Regex("ENTER LANGUAGE").findAll(String(r.link!!.bytes, Charsets.ISO_8859_1)).count()

    /** HP's small lasers are told the time of the job. */
    private fun ByteArray.withoutClock() = String(this, Charsets.ISO_8859_1).replace(Regex("JobAttr4=\\d+"), "").toByteArray(Charsets.ISO_8859_1)

    @Test fun theFirstPagePrintsWhileTheSecondIsStillComing() = Rig().use { r ->
        val s = r.arrive()
        s.give(head + page.copyOf(page.size - 1))
        Thread.sleep(100)
        assertEquals("half a page is not sent", 0, r.link!!.bytes.size)
        s.give(page.copyOfRange(page.size - 1, page.size) + page.copyOf(page.size / 2))
        r.await("page 1") { r.job().pagesDone == 1 && readPcl(r.link.bytes).size == 1 }
        assertFalse(r.job().state.finished)
        Thread.sleep(100)
        assertEquals("nothing of page 2 yet", 1, r.job().pagesDone)
        assertTrue("page 1 is not held back", r.link.bytes.last() == 12.toByte())
        s.give(page.copyOfRange(page.size / 2, page.size)); s.end()
        assertEquals(JobState.DONE, r.finished().state)
        assertEquals(2, r.job().pagesDone)
        assertEquals(1, starts(r))
        assertEquals(0, r.files())
    }

    @Test fun everyLanguageGetsTheSameBytesAsWhenAllOfItWasThere() {
        val urf = Make.urf(620, 877, 75, pages = 4, pixel = picture)
        val pwg = Make.pwg(620, 877, 75, pages = 4, pixel = picture)
        for (language in Language.values()) {
            val doc = if (language.ordinal % 2 == 0) urf else pwg
            val copies = if (language == Language.PCL5 || language == Language.ESCPR) 2 else 1
            val duplex = language.duplex
            val options = JobOptions(copies = copies, duplex = duplex)
            fun run(send: (Slow) -> Unit) = Rig({ it.copy(language = language, duplex = duplex) }).use { r ->
                val s = r.arrive(options); send(s)
                assertEquals("$language", JobState.DONE, r.finished().state)
                assertEquals(4 * copies, r.job().pagesDone)
                r.link!!.bytes
            }
            val whole = Rig({ it.copy(language = language, duplex = duplex) }).use { r ->
                r.server.queue.paused = true
                r.server.submit("report", "Ann", "127.0.0.1", options, doc.inputStream())
                r.server.queue.paused = false
                r.finished(); r.link!!.bytes
            }
            val pieces = run { s -> doc.toList().chunked(doc.size / 9 + 1).forEach { s.give(it.toByteArray()); Thread.sleep(3) }; s.end() }
            assertArrayEquals("$language, two-sided $duplex, $copies copies", whole.withoutClock(), pieces.withoutClock())
        }
    }

    @Test fun aPrinterIsNotLeftWaitingForASlowDocument() = Rig().use { r ->
        r.server.queue.patienceMs = 60
        val s = r.arrive()
        s.give(head + page)
        r.await("the end of the first part") { String(r.link!!.bytes, Charsets.ISO_8859_1).endsWith("\u001bE\u001b%-12345X") }
        r.await("the words") { r.job().words == "Waiting for page 2 to arrive" }
        s.give(page + page)
        r.await("page 3") { r.job().pagesDone == 3 }
        s.end()
        assertEquals(JobState.DONE, r.finished().state)
        assertEquals(3, readPcl(r.link!!.bytes).size)
        assertTrue(String(r.link.bytes, Charsets.ISO_8859_1).endsWith("\u001bE\u001b%-12345X"))
        assertEquals(0, r.link.resets)
    }

    @Test fun twoSidedWaitsForBothSides() = Rig({ it.copy(duplex = true) }).use { r ->
        r.server.queue.patienceMs = 60
        val s = r.arrive(JobOptions(duplex = true))
        s.give(head + page); Thread.sleep(150)
        assertEquals(0, r.link!!.bytes.size)
        s.give(page)
        r.await("one sheet") { r.job().pagesDone == 2 }
        s.give(page); Thread.sleep(150)
        assertEquals("page 3 may still get a back", 2, r.job().pagesDone)
        s.end()
        assertEquals(JobState.DONE, r.finished().state)
        assertEquals(3, r.job().pagesDone)
        assertEquals("the pause was between two sheets", 2, starts(r))
    }

    @Test fun epsonIsToldHowManyPagesFollow() = Rig({ it.copy(language = Language.ESCPR) }).use { r ->
        r.server.queue.patienceMs = 60
        val s = r.arrive()
        s.give(head + page + page); Thread.sleep(100)
        assertEquals("it is not known yet whether one or two follow", 0, r.job().pagesDone)
        s.give(page)
        Thread.sleep(200)
        s.give(page)
        r.await("page 1 and 2") { r.job().pagesDone == 2 }
        Thread.sleep(150)
        s.end()
        assertEquals(JobState.DONE, r.finished().state)
        val sent = String(r.link!!.bytes, Charsets.ISO_8859_1)
        assertEquals(listOf(2, 2, 1, 0), Regex("setn(.)", RegexOption.DOT_MATCHES_ALL).findAll(sent).map { it.groupValues[1][0].code }.toList())
        assertEquals("one print, because it was told that pages follow", 1, Regex("endj").findAll(sent).count())
    }

    @Test fun aLostConnectionKeepsThePagesThatCame() = Rig().use { r ->
        val m = r.request(Op.PRINT_JOB).encode()
        Socket("127.0.0.1", r.url.substringAfterLast(':').toInt()).use { s ->
            val o = s.getOutputStream()
            o.write("POST /ipp/print HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/ipp\r\nContent-Length: 90000000\r\n\r\n".toByteArray())
            o.write(m + head + page + page + page.copyOf(page.size / 3)); o.flush()
            r.await("two pages") { r.server.queue.find(1)?.pagesDone == 2 }
        }
        val j = r.finished()
        assertEquals(JobState.FAILED, j.state)
        assertEquals("The connection was lost while the document was arriving. Only the first 2 pages were printed.", j.message)
        assertEquals(2, readPcl(r.link!!.bytes).size)
        assertTrue(String(r.link.bytes, Charsets.ISO_8859_1).endsWith("\u001bE\u001b%-12345X"))
        assertEquals(0, r.link.resets)
        assertEquals(0, r.files())
        r.print(one); assertEquals(JobState.DONE, r.finished(2).state)
    }

    @Test fun lostBeforeTheFirstPageIsSentNothing() = Rig().use { r ->
        val s = r.arrive(); s.give(head + page.copyOf(page.size / 2)); s.breakOff()
        assertEquals(JobState.FAILED, r.finished().state)
        assertEquals("The connection was lost while the document was arriving", r.job().message)
        assertEquals(0, r.link!!.bytes.size); assertEquals(0, r.files())
    }

    @Test fun cancelWhileWaitingForAPage() = Rig().use { r ->
        for ((n, patience) in listOf(5000L, 30L).withIndex()) {
            r.server.queue.patienceMs = patience
            val s = r.arrive(); val id = n + 1
            s.give(head + page + page.copyOf(100))
            r.await("page 1") { r.job(id).pagesDone == 1 }
            Thread.sleep(100)
            r.server.queue.cancel(r.job(id))
            assertEquals(JobState.CANCELLED, r.finished(id).state)
            assertTrue(String(r.link!!.bytes, Charsets.ISO_8859_1).endsWith("\u001bE\u001b%-12345X"))
            s.give(page); s.breakOff(); Thread.sleep(50)
            assertEquals("the rest is not kept", 0, r.files())
        }
        assertEquals(0, r.link!!.resets)
        r.print(one); assertEquals(JobState.DONE, r.finished(3).state)
    }

    @Test fun unpluggedWhileTheRestIsArriving() = Rig(link = FakeLink().apply { unplugAt = 20_000 }).use { r ->
        val s = r.arrive(); s.give(head + page + page)
        assertEquals(JobState.FAILED, r.finished().state)
        assertTrue(r.job().message.contains("unplugged"))
        s.give(page); s.end(); Thread.sleep(50)
        assertEquals(JobState.FAILED, r.job().state)
        assertEquals(0, r.files())
    }

    @Test fun aSlowDocumentDoesNotKeepTheOthersOut() = Rig().use { r ->
        val s = r.arrive(); s.give(head + page.copyOf(page.size / 2))
        r.print(one); assertEquals("nothing of the first was there yet", JobState.DONE, r.finished(2).state)
        s.give(page.copyOfRange(page.size / 2, page.size))
        r.await("page 1") { r.job().pagesDone == 1 }
        r.server.queue.patienceMs = 50; r.server.queue.othersWaitMs = 300
        Thread.sleep(400)
        assertFalse("nobody waits, so there is time", r.job().state.finished)
        r.print(one)
        assertEquals(JobState.DONE, r.finished(3).state)
        assertEquals(JobState.FAILED, r.job().state)
        assertTrue(r.job().message, r.job().message.contains("too slowly"))
        s.end(); Thread.sleep(50); assertEquals(0, r.files())
    }

    @Test fun strangersWaitForPermissionFirst() = Rig({ it.copy(access = Access.ASK) }).use { r ->
        val s = r.arrive(client = "192.168.7.7"); s.give(head + page + page.copyOf(50)); Thread.sleep(100)
        assertEquals(JobState.HELD, r.job().state); assertEquals(0, r.link!!.bytes.size)
        r.server.allow("192.168.7.7")
        r.await("page 1") { r.job().pagesDone == 1 }
        s.give(page.copyOfRange(50, page.size)); s.end()
        assertEquals(JobState.DONE, r.finished().state)
    }

    @Test fun tooLargeStopsAfterThePagesThatFit() = Rig({ it.copy(maxMegabytes = 1) }).use { r ->
        val s = r.arrive(); s.give(head + page)
        r.await("page 1") { r.job().pagesDone == 1 }
        s.give(ByteArray(2 shl 20))
        assertEquals(JobState.FAILED, r.finished().state)
        assertEquals("The document is too large. Only the first page was printed.", r.job().message)
        assertEquals(0, r.files())
    }

    @Test fun pdfIsNotOpenedBeforeItIsComplete() = Rig().use { r ->
        val s = r.arrive(); s.give("%PDF-1.4 ".toByteArray() + ByteArray(5000) { ' '.code.toByte() }); s.give("2".toByteArray()); Thread.sleep(100)
        assertEquals(JobState.WAITING, r.job().state); assertEquals(0, r.link!!.bytes.size)
        s.end(); assertEquals(JobState.DONE, r.finished().state); assertEquals(2, r.job().pagesDone)
    }

    /** What decides that a page is complete must agree with what prints it, above all for damaged documents. */
    @Test fun followingFindsTheSamePagesAsReading() {
        val random = Random(21)
        val docs = listOf(Make.pwg(120, 90, channels = 3, pages = 4) { x, y -> x * y }, Make.urf(120, 90, pages = 4) { x, y -> x + y }, Make.urf(120, 90, channels = 3, pages = 4) { x, y -> x / 9 * y })
        var whole = 0
        repeat(6000) { i ->
            var d = docs[i % 3].copyOf()
            repeat(random.nextInt(4)) { d[random.nextInt(d.size)] = random.nextInt(256).toByte() }
            if (random.nextInt(3) == 0) d = d.copyOf(random.nextInt(d.size) + 1)
            fun open() = d.inputStream().let { if (i % 3 == 0) PwgReader(it) else UrfReader(it) }
            var read = 0; var ended = 0; var begun = 0
            try { val r = open(); while (true) { val p = r.next() ?: break; val row = ByteArray(p.stride); repeat(p.height) { p.read(row) }; read++ } } catch (e: DocumentException) { }
            try { open().follow({ begun++ }, { ended++ }) } catch (e: DocumentException) { }
            assertEquals("document $i", read, ended)
            assertTrue(begun - ended in 0..1)
            if (read == 4) whole++
        }
        assertTrue("$whole", whole in 500..5500)
    }
}
