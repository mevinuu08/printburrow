package phoneprint

import phoneprint.device.DeviceId
import phoneprint.device.PortStatus
import phoneprint.device.PrinterGoneException
import phoneprint.device.PrinterLink
import phoneprint.ipp.Attr
import phoneprint.ipp.Group
import phoneprint.ipp.Message
import phoneprint.ipp.Op
import phoneprint.ipp.Tag
import phoneprint.job.Format
import phoneprint.job.Job
import phoneprint.job.RenderTarget
import phoneprint.job.Renderer
import phoneprint.mdns.Link
import phoneprint.raster.DocumentException
import phoneprint.raster.Page
import phoneprint.raster.PageSource
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.nio.file.Files

/** A pretend cable and printer that remembers every byte. */
class FakeLink(id: String = "MFG:Test;MDL:Laser;CMD:PJL,PCL,PCLXL;") : PrinterLink {
    override val id = DeviceId(id)
    private val got = ByteArrayOutputStream()
    @Volatile var paper = true
    @Volatile var plugged = true
    @Volatile var resets = 0
    /** Pull the cable after this many bytes. */
    @Volatile var unplugAt = Int.MAX_VALUE
    val bytes: ByteArray get() = synchronized(got) { got.toByteArray() }

    override fun write(data: ByteArray, length: Int, cancelled: () -> Boolean) {
        while (!paper && plugged && !cancelled()) Thread.sleep(5)
        if (cancelled()) return
        val size = synchronized(got) { got.write(data, 0, length); got.size() }
        if (size > unplugAt) plugged = false
        if (!plugged) throw PrinterGoneException()
    }
    override fun status() = if (plugged) PortStatus(!paper, true, !paper) else null
    override fun reset() { resets++ }
    override fun close() {}
}

/** Draws "PDF" files as plain grey pages: the number of pages is the last character of the file. A real PDF, such as the test page, has one. */
object FakeRenderer : Renderer {
    override fun open(file: File, format: Format, target: RenderTarget): PageSource {
        val count = file.readText(Charsets.ISO_8859_1).trim().let { if (it.endsWith("%%EOF")) 1 else it.last().digitToIntOrNull() } ?: throw DocumentException("The PDF is damaged or locked")
        var n = 0
        return object : PageSource {
            override fun next(): Page? {
                while (n < count && !target.wants(n + 1)) n++
                if (n++ >= count) return null
                val m = target.media
                return object : Page(m.fullWidth, m.fullHeight, m.dpi, m.dpi, if (target.colour) 3 else 1) { override fun read(row: ByteArray) = row.fill(0) }
            }
            override fun close() {}
        }
    }
}

/** The whole server on this computer's own address. */
class Rig(config: (ServerConfig) -> ServerConfig = { it }, val link: FakeLink? = FakeLink()) : Closeable {
    /** What a screen would show: the job states as they were when the server last said that something changed. */
    @Volatile var shown: List<phoneprint.job.JobState> = emptyList()
    val asked = java.util.concurrent.LinkedBlockingQueue<String>()
    val spool: File = Files.createTempDirectory("spool").toFile()
    val server = PrintServer(File(spool, "s"), FakeRenderer, config(ServerConfig("Test Printer", "0f6a2c1e-7a54-4b7e-9d3c-5d1f0c2b8a01", port = 0)), "test-host", object : PrintServer.Events {
        override fun askPermission(client: String, user: String) { asked += user }
        @Suppress("UNNECESSARY_SAFE_CALL")
        override fun changed() { screen?.invoke() }
    })
    @Volatile private var screen: (() -> Unit)? = null
    val url: String
    init {
        screen = { shown = server.queue.list().map { it.state } }
        link?.let { server.connect(it) }
        val lo = NetworkInterface.getByName("lo") ?: NetworkInterface.getNetworkInterfaces().toList().first { it.isLoopback }
        server.goOnline(listOf(Link(lo, lo.inetAddresses.toList())))
        url = "http://127.0.0.1:${port()}"
    }

    private fun port(): Int { val f = PrintServer::class.java.getDeclaredField("http"); f.isAccessible = true; return (f.get(server) as phoneprint.http.HttpServer).boundPort }
    override fun close() { server.close(); spool.deleteRecursively() }

    fun request(op: Int, vararg extra: Attr, job: List<Attr> = emptyList()) = Message(2, 0, op, 7).also { m ->
        m.groups += Group(Tag.OPERATION, mutableListOf(Attr("attributes-charset", Tag.CHARSET, "utf-8"), Attr("attributes-natural-language", Tag.LANGUAGE, "en"),
            Attr("printer-uri", Tag.URI, "ipp://127.0.0.1/ipp/print"), Attr("requesting-user-name", Tag.NAME, "anna"), *extra))
        if (job.isNotEmpty()) m.groups += Group(Tag.JOB, job.toMutableList())
    }

    fun send(m: Message, document: ByteArray = ByteArray(0)): Message = Message.decode(post(m.encode() + document).second.inputStream())

    fun post(body: ByteArray, headers: Map<String, String> = mapOf("Content-Type" to "application/ipp"), path: String = "/ipp/print"): Pair<Int, ByteArray> {
        val c = URL(url + path).openConnection() as HttpURLConnection
        c.doOutput = true
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.setChunkedStreamingMode(8192)
        c.outputStream.use { it.write(body) }
        return c.responseCode to (if (c.responseCode < 400) c.inputStream else c.errorStream).use { it.readBytes() }
    }

    fun get(path: String): Pair<Int, String> {
        val c = URL(url + path).openConnection() as HttpURLConnection
        return c.responseCode to String((if (c.responseCode < 400) c.inputStream else c.errorStream).use { it.readBytes() })
    }

    fun print(document: ByteArray, vararg options: Attr) = send(request(Op.PRINT_JOB, Attr("job-name", Tag.NAME, "letter"), job = options.toList()), document)

    fun job(id: Int = 1) = server.queue.find(id)!!
    fun await(what: String = "a finished job", timeout: Int = 8000, test: () -> Boolean) {
        val end = System.currentTimeMillis() + timeout
        while (!test()) { if (System.currentTimeMillis() > end) throw AssertionError("no $what in time: ${server.queue.list().map { "${it.state} ${it.message}" }}"); Thread.sleep(5) }
    }
    fun finished(id: Int = 1): Job { await { job(id).state.finished }; return job(id) }
    fun files() = File(spool, "s").listFiles()!!.size
}

/** Makes raster documents. Written separately from the readers, straight from the two formats' descriptions. */
object Make {
    fun packed(line: ByteArray, unit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val n = line.size / unit
        fun same(a: Int, b: Int) = (0 until unit).all { line[a * unit + it] == line[b * unit + it] }
        var i = 0
        while (i < n) {
            var run = 1
            while (i + run < n && run < 128 && same(i, i + run)) run++
            if (run > 1) { out.write(run - 1); out.write(line, i * unit, unit); i += run; continue }
            var lit = 1
            while (i + lit < n && lit < 128 && !(i + lit + 1 < n && same(i + lit, i + lit + 1))) lit++
            if (lit == 1) { out.write(0) } else out.write(257 - lit)
            out.write(line, i * unit, lit * unit); i += lit
        }
        return out.toByteArray()
    }

    /** [pixel] gives grey, or RGB as 0xRRGGBB when [channels] is 3. */
    private fun rows(out: ByteArrayOutputStream, w: Int, h: Int, channels: Int, pixel: (Int, Int) -> Int) {
        var y = 0
        fun line(at: Int) = ByteArray(w * channels) { i -> if (channels == 1) pixel(i, at).toByte() else (pixel(i / 3, at) shr (16 - 8 * (i % 3))).toByte() }
        while (y < h) {
            val l = line(y)
            var again = 1
            while (y + again < h && again < 256 && line(y + again).contentEquals(l)) again++
            out.write(again - 1); out.write(packed(l, channels))
            y += again
        }
    }

    fun pwg(w: Int, h: Int, dpi: Int = 300, channels: Int = 1, pages: Int = 1, pixel: (Int, Int) -> Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("RaS2".toByteArray())
        repeat(pages) { out.write(pwgHeader(w, h, dpi, channels)); rows(out, w, h, channels, pixel) }
        return out.toByteArray()
    }

    fun pwgHeader(w: Int, h: Int, dpi: Int, channels: Int, bitsPerPixel: Int = 8 * channels, lineBytes: Int = w * channels, space: Int = if (channels == 1) 18 else 19): ByteArray {
        val b = java.nio.ByteBuffer.allocate(1796)
        b.position(0); b.put("PwgRaster".toByteArray())
        b.putInt(276, dpi); b.putInt(280, dpi); b.putInt(372, w); b.putInt(376, h); b.putInt(384, 8); b.putInt(388, bitsPerPixel); b.putInt(392, lineBytes); b.putInt(400, space); b.putInt(420, channels)
        return b.array()
    }

    fun urf(w: Int, h: Int, dpi: Int = 300, channels: Int = 1, pages: Int = 1, pixel: (Int, Int) -> Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("UNIRAST\u0000".toByteArray()); DataOutputStream(out).writeInt(pages)
        repeat(pages) {
            val b = java.nio.ByteBuffer.allocate(32)
            b.put(0, (8 * channels).toByte()); b.put(1, if (channels == 1) 0 else 1); b.put(2, 1); b.put(3, 4); b.putInt(12, w); b.putInt(16, h); b.putInt(20, dpi)
            out.write(b.array()); rows(out, w, h, channels, pixel)
        }
        return out.toByteArray()
    }
}

/** Reads back the PCL 5 we write: rows of dots for each page. */
fun readPcl(b: ByteArray): List<List<BooleanArray>> {
    val pages = ArrayList<List<BooleanArray>>()
    var rows = ArrayList<BooleanArray>()
    var width = 0
    var i = 0
    while (i < b.size) {
        if (b[i] == 12.toByte()) { pages += rows; rows = ArrayList(); i++; continue }
        if (b[i] != 27.toByte()) { i++; continue }
        var e = i + 1
        while (b[e].toInt().toChar() !in 'A'..'Z') e++
        val s = String(b, i + 1, e - i, Charsets.ISO_8859_1)
        i = e + 1
        Regex("\\*r(\\d+)s").find(s)?.let { width = it.groupValues[1].toInt() }
        if (s.startsWith("*b") && s.endsWith("W")) {
            val n = s.substring(2, s.length - 1).toInt()
            val row = ByteArray((width + 7) / 8)
            var p = i; var o = 0
            while (p < i + n) { val c = b[p++].toInt(); if (c >= 0) repeat(c + 1) { row[o++] = b[p++] } else if (c != -128) { repeat(1 - c) { row[o++] = b[p] }; p++ } }
            i += n
            rows.add(BooleanArray(width) { row[it / 8].toInt() shr (7 - it % 8) and 1 == 1 })
        }
    }
    return pages
}
