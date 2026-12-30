package phoneprint

import phoneprint.driver.HpXqx
import phoneprint.driver.HpZjs
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.raster.FittedPage
import phoneprint.raster.Paper
import phoneprint.raster.PwgReader
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Not a test, but a stopwatch: how long each printer language takes for a page, and a fingerprint of all bytes, to see
 * that a faster version still prints the same. How to run it is in tools/README.md.
 *
 *   make IN.ppm OUT.pwg DPI     turns a picture into the document that a phone or computer would send
 *   time FOLDER [ROUNDS]        prints every .pwg in the folder in every language
 */
object Speed {
    private class Print : OutputStream() {
        var digest: MessageDigest? = null
        var size = 0L
        override fun write(b: Int) { size++; digest?.update(b.toByte()) }
        override fun write(b: ByteArray, off: Int, len: Int) { size += len; digest?.update(b, off, len) }
    }

    private fun once(document: ByteArray, setup: PrintSetup, out: Print) {
        val driver = setup.language.driver
        val media = driver.media(setup)
        val buffered = out.buffered(64 * 1024)
        driver.begin(buffered, setup)
        PwgReader(document.inputStream()).use { d ->
            var n = 0
            while (true) { val p = d.next() ?: break; driver.page(buffered, setup, media, FittedPage(p, media, setup.colour), ++n, 0) }
        }
        driver.end(buffered, setup)
        buffered.flush()
    }

    private fun make(from: File, to: File, dpi: Int) {
        val b = from.readBytes()
        var at = 0
        fun word(): String { val s = StringBuilder(); while (b[at] > 32) s.append(b[at++].toInt().toChar()); at++; return s.toString() }
        val channels = if (word() == "P6") 3 else 1
        val w = word().toInt(); val h = word().toInt(); word()
        val start = at
        to.writeBytes(Make.pwg(w, h, dpi, channels) { x, y ->
            val i = start + (y * w + x) * channels
            if (channels == 1) b[i].toInt() and 255 else ((b[i].toInt() and 255) shl 16) or ((b[i + 1].toInt() and 255) shl 8) or (b[i + 2].toInt() and 255)
        })
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args[0] == "make") return make(File(args[1]), File(args[2]), args[3].toInt())
        HpZjs.clock = { "20260101000000" }; HpXqx.clock = { "20260101000000" }
        val rounds = args.getOrNull(2)?.toInt() ?: 5
        var all = 0L
        for (file in File(args[1]).listFiles()!!.filter { it.name.endsWith(".pwg") }.sortedBy { it.name }) {
            val document = file.readBytes()
            for (l in Language.values()) for (colour in if (l.colour) listOf(false, true) else listOf(false)) {
                val setup = PrintSetup(l, if (l == Language.ESCPOS) Paper.ROLL_80 else Paper.A4, l.dpis.last(), colour, false, pjl = true)
                val print = Print().apply { digest = MessageDigest.getInstance("SHA-256") }
                once(document, setup, print)
                val times = LongArray(rounds) { val t = System.nanoTime(); once(document, setup, Print()); (System.nanoTime() - t) / 1000 }.sorted()
                all += times[rounds / 2]
                println("%-14s %-10s %-6s %7.0f ms %9d bytes %s".format(file.name, l, if (colour) "colour" else "grey", times[rounds / 2] / 1000.0, print.size, print.digest!!.digest().take(8).joinToString("") { "%02x".format(it) }))
            }
        }
        println("all: ${all / 1000} ms")
    }
}
