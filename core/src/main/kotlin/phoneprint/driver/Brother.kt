package phoneprint.driver

import phoneprint.raster.Dither
import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Brother's own raster language (HBP), used by most of their cheaper mono lasers and by rebranded ones.
 *
 * Brother does not publish it. This is a Kotlin version of brlaser by Peter De Wachter
 * (https://github.com/pdewacht/brlaser, GPL-2.0-or-later), which has been used with these printers for years.
 */
object Brother : Driver {
    private const val LINES_PER_BAND = 64
    private const val MAX_BLOCK = 16350

    override fun media(setup: PrintSetup) = Media(setup.paper, 282, 564, 282, 282, setup.dpi)

    override fun begin(out: OutputStream, setup: PrintSetup) {
        out.write(ByteArray(128))
        out.ascii("$UEL@PJL\n@PJL JOB NAME=\"Print\"\n")
        val paper = when (setup.paper) { Paper.LETTER -> "LETTER"; Paper.LEGAL -> "LEGAL"; Paper.A5 -> "A5"; else -> "A4" }
        out.ascii("$UEL@PJL\n@PJL SET RAS1200MODE = FALSE\n@PJL SET RESOLUTION = ${setup.dpi}\n@PJL SET ECONOMODE = OFF\n")
        out.ascii("@PJL SET SOURCETRAY = AUTO\n@PJL SET MEDIATYPE = PLAIN\n@PJL SET PAPER = $paper\n@PJL SET PAGEPROTECT = AUTO\n")
        out.ascii("@PJL SET ORIENTATION = PORTRAIT\n@PJL ENTER LANGUAGE = PCL\n\u001bE\u001b&l1X")
        // brlaser sends 2S. Cprinter's tests on an HL-2240D found that ignored, and 1S working for the long edge.
        if (setup.duplex) out.ascii(if (setup.duplexShortEdge) "\u001b&l2S" else "\u001b&l1S")
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val grey = ByteArray(page.width)
        var line = ByteArray((page.width + 7) / 8)
        var reference = ByteArray(line.size)
        val dither = Dither(page.width)
        val block = ByteArrayOutputStream()
        var lines = 0
        fun flush() {
            if (lines == 0) return
            out.ascii("${block.size() + 2}w"); out.write(0); out.write(lines)
            block.writeTo(out)
            block.reset(); lines = 0
        }
        out.ascii("\u001b*b1030m")
        for (y in 0 until page.height) {
            page.read(grey)
            val any = dither.line(grey, line, page.white)
            var encoded: ByteArray
            if (y % LINES_PER_BAND == 0) { flush(); encoded = encode(line, any, null) }
            else {
                encoded = encode(line, any, reference)
                if (block.size() + encoded.size >= MAX_BLOCK) { flush(); encoded = encode(line, any, null) }
            }
            block.write(encoded)
            lines++
            val t = line; line = reference; reference = t
        }
        flush()
        out.ascii("1030M\u000c")
    }

    override fun end(out: OutputStream, setup: PrintSetup) = out.ascii("$UEL@PJL\n@PJL EOJ NAME=\"Print\"\n$UEL\n")

    /** One line as a list of edits to the line above it, or to nothing at the start of a block. */
    private fun encode(line: ByteArray, any: Boolean, reference: ByteArray?): ByteArray {
        if (!any) return byteArrayOf(-1)
        val out = ByteArrayOutputStream(line.size + 16)
        if (reference == null) {
            out.write(1)
            substitute(out, 0, line, 0, line.size)
            return out.toByteArray()
        }
        var end = line.size
        while (end > 0 && line[end - 1] == reference[end - 1]) end--
        out.write(0) // the number of edits, filled in below
        var edits = 0
        var at = 0
        while (true) {
            val from = at
            while (at < end && line[at] == reference[at]) at++
            if (at == end) break
            val offset = at - from
            if (++edits == 254) { substitute(out, offset, line, at, end); break }
            val n = substituteLength(line, reference, at, end)
            if (n > 0) { substitute(out, offset, line, at, at + n); at += n }
            else {
                var r = at
                while (r < end && line[r] == line[at]) r++
                repeat(out, offset, r - at, line[at])
                at = r
            }
        }
        return out.toByteArray().also { it[0] = edits.toByte() }
    }

    private fun substituteLength(line: ByteArray, reference: ByteArray, from: Int, end: Int): Int {
        var prev = from
        var i = from
        while (i + 1 < end) {
            if (line[i] == reference[i] && line[i + 1] == reference[i + 1]) return i - from
            if (line[i] == line[i + 1] && line[i] == line[prev]) return prev - from
            prev = i
            i++
        }
        return end - from
    }

    private fun overflow(out: ByteArrayOutputStream, value: Int) {
        if (value < 0) return
        repeat(value / 255) { out.write(255) }
        out.write(value % 255)
    }

    private fun substitute(out: ByteArrayOutputStream, offset: Int, b: ByteArray, from: Int, to: Int) {
        val count = to - from - 1
        out.write((minOf(offset, 15) shl 3) or minOf(count, 7))
        overflow(out, offset - 15); overflow(out, count - 7)
        out.write(b, from, to - from)
    }

    private fun repeat(out: ByteArrayOutputStream, offset: Int, length: Int, value: Byte) {
        val count = length - 2
        out.write(128 or (minOf(offset, 3) shl 5) or minOf(count, 31))
        overflow(out, offset - 3); overflow(out, count - 31)
        out.write(value.toInt())
    }
}
