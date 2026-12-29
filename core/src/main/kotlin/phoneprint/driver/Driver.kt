package phoneprint.driver

import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream

/** How a printer should be spoken to, after looking at what it says about itself and the user's settings. */
data class PrintSetup(
    val language: Language,
    val paper: Paper,
    val dpi: Int,
    val colour: Boolean,
    val duplex: Boolean,
    val duplexShortEdge: Boolean = false,
    /** The printer understands PJL, which lets us name the language we are about to use. */
    val pjl: Boolean = false,
    /** The model name, for the few languages where models differ. */
    val model: String = "",
    val cut: Boolean = true,
    /** Receipt printers: dots across the print head. */
    val headDots: Int = 576,
    /** Take more time for a better print, where that is not the same as more dots. */
    val fine: Boolean = false,
)

/**
 * Writes pages in one printer language.
 *
 * Pages arrive already fitted: exactly [media] in size, grey or RGB, top to bottom. `left` is how many pages
 * still follow this one, and is only right for a [Language] that says it counts pages.
 */
interface Driver {
    fun media(setup: PrintSetup): Media
    fun begin(out: OutputStream, setup: PrintSetup)
    fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int)
    fun end(out: OutputStream, setup: PrintSetup)
}

enum class Language(val label: String, val driver: Driver, val dpis: List<Int>, val colour: Boolean = false, val duplex: Boolean = true, val countsPages: Boolean = false) {
    PCL5("PCL 5", Pcl5, listOf(300, 600)),
    PCLXL("PCL 6 (XL)", PclXl, listOf(300, 600), colour = true),
    POSTSCRIPT("PostScript", PostScript, listOf(300, 600), colour = true),
    BROTHER("Brother laser", Brother, listOf(600)),
    HPZJS("HP LaserJet (ZjStream)", HpZjs, listOf(600), duplex = false),
    HPXQX("HP LaserJet (XQX)", HpXqx, listOf(600), duplex = false),
    ESCPR("Epson inkjet (ESC/P-R)", EpsonInkjet, listOf(360), colour = true, duplex = false, countsPages = true),
    ESCPOS("Receipt printer (ESC/POS)", EscPos, listOf(203), duplex = false);
}

/** A printable area of exactly this many dots, for printers that count on it. */
internal fun exactMedia(paper: Paper, dpi: Int, x: Int, y: Int, width: Int, height: Int): Media {
    fun mm(dots: Int) = Math.round(dots * 2540.0 / dpi).toInt()
    return Media(paper, mm(x), mm(y), paper.width - mm(x) - mm(width), paper.height - mm(y) - mm(height), dpi)
}

internal fun OutputStream.ascii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

internal const val UEL = "\u001b%-12345X"

/** PackBits, which printers call "TIFF" or "RLE" compression. Returns the number of bytes written to [out]. */
internal fun packBits(src: ByteArray, length: Int, out: ByteArray): Int {
    var o = 0
    var i = 0
    while (i < length) {
        var run = 1
        while (run < 128 && i + run < length && src[i + run] == src[i]) run++
        if (run >= 3 || (run == 2 && i + 2 >= length)) {
            out[o++] = (257 - run).toByte(); out[o++] = src[i]
            i += run
        } else {
            val start = i
            while (i < length && i - start < 128) {
                if (i + 2 < length && src[i] == src[i + 1] && src[i] == src[i + 2]) break
                i++
            }
            out[o++] = (i - start - 1).toByte()
            System.arraycopy(src, start, out, o, i - start)
            o += i - start
        }
    }
    return o
}

internal fun packBitsRoom(n: Int) = n + n / 64 + 16

/** Length without the zero bytes at the end. */
internal fun usedLength(b: ByteArray): Int {
    var n = b.size
    while (n > 0 && b[n - 1] == 0.toByte()) n--
    return n
}
