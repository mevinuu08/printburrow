package phoneprint.driver

import phoneprint.raster.Media
import phoneprint.raster.Page
import java.io.OutputStream
import java.util.Locale

/** PostScript Level 2 (1991) and later. Text only, so it also survives cables and boxes that are not 8-bit clean. */
object PostScript : Driver {
    override fun media(setup: PrintSetup) = Media(setup.paper, 423, 423, 423, 423, setup.dpi)

    override fun begin(out: OutputStream, setup: PrintSetup) {
        if (setup.pjl) out.ascii("$UEL@PJL\r\n@PJL ENTER LANGUAGE=POSTSCRIPT\r\n")
        val w = points(setup.paper.width); val h = points(setup.paper.height)
        // Each request is tried on its own, because a printer without that feature would stop with an error.
        out.ascii("%!PS-Adobe-3.0\n%%LanguageLevel: 2\n%%Pages: (atend)\n%%EndComments\n")
        out.ascii("/try{{setpagedevice}stopped{pop}if}bind def\n<</PageSize[$w $h]>>try\n")
        out.ascii("<</Duplex ${setup.duplex}/Tumble ${setup.duplex && setup.duplexShortEdge}>>try\n")
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val rgb = page.channels == 3
        out.ascii("%%Page: $number $number\nsave\n/Device${if (rgb) "RGB" else "Gray"} setcolorspace\n")
        out.ascii("${points(media.left)} ${points(media.bottom)} translate ${num(page.width * 72.0 / media.dpi)} ${num(page.height * 72.0 / media.dpi)} scale\n")
        out.ascii("<</ImageType 1/Width ${page.width}/Height ${page.height}/BitsPerComponent 8/Decode[${if (rgb) "0 1 0 1 0 1" else "0 1"}]")
        out.ascii("/ImageMatrix[${page.width} 0 0 -${page.height} 0 ${page.height}]/DataSource currentfile/ASCII85Decode filter/RunLengthDecode filter>>image\n")
        val a85 = Ascii85(out)
        val row = ByteArray(page.stride)
        val packed = ByteArray(packBitsRoom(row.size))
        val blank = packed.copyOf(packBits(ByteArray(row.size) { -1 }, row.size, packed))
        repeat(page.height) {
            page.read(row)
            if (page.white) { a85.write(blank, blank.size); return@repeat }
            a85.write(packed, packBits(row, row.size, packed))
        }
        a85.write(byteArrayOf(-128), 1) // end of run-length data
        a85.finish()
        out.ascii("\nrestore showpage\n")
    }

    override fun end(out: OutputStream, setup: PrintSetup) {
        out.ascii("%%Trailer\n%%EOF\n")
        out.ascii(if (setup.pjl) UEL else "\u0004")
    }

    private fun num(v: Double) = String.format(Locale.ROOT, "%.3f", v)
    private fun points(hundredths: Int) = num(hundredths * 72 / 2540.0)

    private class Ascii85(private val out: OutputStream) {
        private var word = 0L
        private var count = 0
        private val buffer = ByteArray(8192)
        private var used = 0
        private var column = 0

        fun write(b: ByteArray, n: Int) {
            var i = 0
            while (i < n) {
                if (count == 0 && i + 4 <= n) {
                    word = ((b[i].toLong() and 255) shl 24) or ((b[i + 1].toLong() and 255) shl 16) or ((b[i + 2].toLong() and 255) shl 8) or (b[i + 3].toLong() and 255)
                    i += 4
                    group(5); word = 0
                    continue
                }
                word = (word shl 8) or (b[i++].toLong() and 255)
                if (++count == 4) { group(5); word = 0; count = 0 }
            }
        }

        private fun group(chars: Int) {
            if (used + 8 > buffer.size) flush()
            if (chars == 5 && word == 0L) { put('z'.code); return }
            // Dividing by a fixed number is much faster than by a changing one, and the top digit makes the rest fit an Int.
            val high = (word / 52200625).toInt()
            val rest = (word - high * 52200625L).toInt()
            val d3 = rest / 85; val d2 = d3 / 85; val d1 = d2 / 85
            val c0 = 33 + high; val c1 = 33 + d1; val c2 = 33 + d2 - d1 * 85; val c3 = 33 + d3 - d2 * 85; val c4 = 33 + rest - d3 * 85
            if (chars == 5 && column in 1..95) {
                val b = buffer; val u = used
                b[u] = c0.toByte(); b[u + 1] = c1.toByte(); b[u + 2] = c2.toByte(); b[u + 3] = c3.toByte(); b[u + 4] = c4.toByte()
                used = u + 5; column += 5
                return
            }
            put(c0); put(c1)
            if (chars > 2) put(c2)
            if (chars > 3) put(c3)
            if (chars > 4) put(c4)
        }

        private fun put(c: Int) {
            // A line must not start with %, or a spooler may take it for a comment.
            if (column >= 100 || (column == 0 && c == '%'.code)) { buffer[used++] = if (column == 0) ' '.code.toByte() else '\n'.code.toByte(); column = 0; if (used + 8 > buffer.size) flush() }
            buffer[used++] = c.toByte(); column++
        }

        private fun flush() { out.write(buffer, 0, used); used = 0 }

        fun finish() {
            if (count > 0) { val n = count; word = word shl (8 * (4 - n)); if (word == 0L) { repeat(n + 1) { put('!'.code) } } else group(n + 1) }
            flush()
            out.ascii("~>")
        }
    }
}
