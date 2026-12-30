package phoneprint.driver

import phoneprint.raster.Dither
import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream

/** ESC/POS, the language of till and receipt printers. The page is drawn as a picture and blank paper at the end is saved. */
object EscPos : Driver {
    private const val BAND = 64

    /** The print head is narrower than the paper: usually 72 of 80 mm, or 48 of 58 mm. */
    override fun media(setup: PrintSetup): Media {
        val printable = setup.headDots * 2540 / setup.dpi
        val side = (setup.paper.width - printable) / 2
        return Media(setup.paper, side, 0, side, 0, setup.dpi)
    }

    override fun begin(out: OutputStream, setup: PrintSetup) = out.ascii("\u001b@")

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val across = setup.headDots / 8
        val grey = ByteArray(page.width)
        val bits = ByteArray((page.width + 7) / 8)
        val dither = Dither(page.width)
        var blankBands = 0
        var printed = false
        var y = 0
        while (y < page.height) {
            val lines = minOf(BAND, page.height - y)
            val band = ByteArray(across * lines)
            var any = false
            for (i in 0 until lines) {
                page.read(grey)
                if (dither.line(grey, bits, page.white)) any = true
                System.arraycopy(bits, 0, band, i * across, minOf(bits.size, across))
            }
            y += lines
            if (!any) { blankBands++; continue }
            // Blank space before the first mark is skipped too: receipts have no top margin.
            if (printed) repeat(blankBands) { raster(out, across, ByteArray(across * BAND)) }
            blankBands = 0
            printed = true
            raster(out, across, band)
        }
        out.ascii("\u001bd\u0004")
        if (setup.cut) out.write(byteArrayOf(0x1d, 'V'.code.toByte(), 66, 0))
    }

    private fun raster(out: OutputStream, across: Int, band: ByteArray) {
        val lines = band.size / across
        out.write(byteArrayOf(0x1d, 'v'.code.toByte(), '0'.code.toByte(), 0, across.toByte(), (across shr 8).toByte(), lines.toByte(), (lines shr 8).toByte()))
        out.write(band)
    }

    override fun end(out: OutputStream, setup: PrintSetup) {}
}
