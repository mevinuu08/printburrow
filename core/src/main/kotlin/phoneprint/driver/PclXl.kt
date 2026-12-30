package phoneprint.driver

import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** HP PCL XL, also sold as PCL 6. A binary language that carries grey and colour, so the printer makes its own dots. */
object PclXl : Driver {
    private const val BAND = 32

    override fun media(setup: PrintSetup) = Media(setup.paper, 423, 423, 423, 423, setup.dpi)

    private class Codes {
        val b = ByteArrayOutputStream()
        fun ubyte(attr: Int, v: Int) = apply { b.write(0xc0); b.write(v); attr(attr) }
        fun uint16(attr: Int, v: Int) = apply { b.write(0xc1); u16(v); attr(attr) }
        fun pair(attr: Int, x: Int, y: Int) = apply { b.write(0xd1); u16(x); u16(y); attr(attr) }
        fun op(code: Int) = apply { b.write(code) }
        fun data(length: Int) = apply { b.write(0xfa); u16(length and 0xffff); u16(length ushr 16) }
        private fun attr(a: Int) { b.write(0xf8); b.write(a) }
        private fun u16(v: Int) { b.write(v and 255); b.write(v shr 8 and 255) }
        fun to(out: OutputStream) = b.writeTo(out)
    }

    override fun begin(out: OutputStream, setup: PrintSetup) {
        if (setup.pjl) out.ascii("$UEL@PJL\r\n@PJL SET RESOLUTION=${setup.dpi}\r\n@PJL ENTER LANGUAGE=PCLXL\r\n")
        out.ascii(") HP-PCL XL;2;0;Comment\n")
        Codes().pair(137, setup.dpi, setup.dpi).ubyte(134, 0).ubyte(143, 0).op(0x41) // BeginSession: inches, no error pages
            .ubyte(136, 0).ubyte(130, 1).op(0x48) // OpenDataSource: in this stream, low byte first
            .to(out)
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val size = when (setup.paper) { Paper.LETTER -> 0; Paper.LEGAL -> 1; Paper.A5 -> 16; else -> 2 }
        val c = Codes().ubyte(40, 0).ubyte(37, size).ubyte(38, 1) // portrait, paper size, automatic tray
        if (setup.duplex) c.ubyte(53, if (setup.duplexShortEdge) 0 else 1).ubyte(54, (number - 1) and 1) else c.ubyte(52, 0)
        c.op(0x43) // BeginPage
            .pair(42, media.x, media.y).op(0x75) // SetPageOrigin
            .ubyte(3, if (page.channels == 3) 2 else 1).op(0x6a) // SetColorSpace
            .ubyte(44, 204).op(0x7b) // SetROP: copy
            .pair(76, 0, 0).op(0x6b) // SetCursor
            .ubyte(100, 0).ubyte(98, 2).uint16(108, page.width).uint16(107, page.height).pair(103, page.width, page.height).op(0xb0)
            .to(out)
        val row = ByteArray(page.stride)
        val padded = ByteArray((page.stride + 3) and -4)
        val packed = ByteArray(packBitsRoom(padded.size))
        // A white line is always the same.
        System.arraycopy(ByteArray(row.size) { -1 }, 0, padded, 0, row.size)
        val blank = packed.copyOf(packBits(padded, padded.size, packed))
        val band = ByteArrayOutputStream(64 * 1024)
        var y = 0
        while (y < page.height) {
            val lines = minOf(BAND, page.height - y)
            band.reset()
            repeat(lines) {
                page.read(row)
                if (page.white) { band.write(blank, 0, blank.size); return@repeat }
                System.arraycopy(row, 0, padded, 0, row.size)
                band.write(packed, 0, packBits(padded, padded.size, packed))
            }
            Codes().uint16(109, y).uint16(99, lines).ubyte(101, 1).op(0xb1).data(band.size()).to(out) // ReadImage, RLE
            band.writeTo(out)
            y += lines
        }
        Codes().op(0xb2).uint16(49, 1).op(0x44).to(out) // EndImage, EndPage
    }

    override fun end(out: OutputStream, setup: PrintSetup) {
        Codes().op(0x49).op(0x42).to(out) // CloseDataSource, EndSession
        if (setup.pjl) out.ascii(UEL)
    }
}
