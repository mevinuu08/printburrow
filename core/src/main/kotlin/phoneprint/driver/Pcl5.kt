package phoneprint.driver

import phoneprint.raster.Dither
import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream

/**
 * HP PCL 5, black and white. Pages are sent as one picture, using only commands that go back to the
 * LaserJet III (1990), so nearly every office laser printer made since then can read it.
 *
 * PCL places things from the edge of a "logical page" that starts about 6 mm in from the paper's left
 * edge, so that is also our margin.
 */
object Pcl5 : Driver {
    private val EMPTY = "\u001b*b0W".toByteArray()

    override fun media(setup: PrintSetup): Media {
        val side = if (setup.paper.width == 21590) 635 else 601
        return Media(setup.paper, side, 423, side, 423, setup.dpi)
    }

    override fun begin(out: OutputStream, setup: PrintSetup) {
        if (setup.pjl) out.ascii("$UEL@PJL\r\n@PJL SET RESOLUTION=${setup.dpi}\r\n@PJL ENTER LANGUAGE=PCL\r\n")
        out.ascii("\u001bE")
        val size = when (setup.paper) { Paper.LETTER -> 2; Paper.LEGAL -> 3; Paper.A5 -> 25; else -> 26 }
        val sides = if (!setup.duplex) 0 else if (setup.duplexShortEdge) 2 else 1
        // One copy, paper size, portrait, sides, no top margin, resolution.
        out.ascii("\u001b&l1X\u001b&l${size}A\u001b&l0O\u001b&l${sides}S\u001b&l0E\u001b*t${setup.dpi}R\u001b&u${setup.dpi}D")
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val grey = ByteArray(page.width)
        val bits = ByteArray((page.width + 7) / 8)
        val packed = ByteArray(packBitsRoom(bits.size))
        val dither = Dither(page.width)
        out.ascii("\u001b*p0x${media.y}Y\u001b*r0F\u001b*r${page.width}s${page.height}T\u001b*r1A\u001b*b2M")
        repeat(page.height) {
            page.read(grey)
            if (!dither.line(grey, bits, page.white)) { out.write(EMPTY); return@repeat }
            val n = packBits(bits, usedLength(bits), packed)
            out.ascii("\u001b*b${n}W")
            out.write(packed, 0, n)
        }
        out.ascii("\u001b*rB\u000c")
    }

    override fun end(out: OutputStream, setup: PrintSetup) {
        out.ascii("\u001bE")
        if (setup.pjl) out.ascii(UEL)
    }
}
