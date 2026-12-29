package phoneprint.driver

import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream

/**
 * Epson ESC/P-R, spoken by nearly every Epson inkjet since about 2007. The printer gets plain RGB lines at 360 dpi and
 * mixes the inks itself, so no colour tables are needed.
 *
 * Written after Epson's own free driver, "epson-inkjet-printer-escpr" (copyright Seiko Epson Corporation,
 * GPL-2.0-or-later). The bytes are the same as that driver's, which EpsonTest checks.
 */
object EpsonInkjet : Driver {
    private const val WHITE: Byte = -1
    private const val MARGIN = 42 // Dots at 360 dpi: 3 mm.

    /** Epson rounds paper sizes down in places, so the exact numbers of dots come from its table. */
    private fun dots(p: Paper) = when (p) {
        Paper.LETTER -> 3060 to 3960
        Paper.LEGAL -> 3060 to 5040
        Paper.A5 -> 2098 to 2976
        else -> 2976 to 4209
    }

    override fun media(setup: PrintSetup): Media {
        val (w, h) = dots(setup.paper)
        return exactMedia(setup.paper, 360, MARGIN, MARGIN, w - 2 * MARGIN, h - 2 * MARGIN)
    }

    private fun OutputStream.command(group: Char, name: String, vararg data: Int) {
        write(0x1b); write(group.code)
        val n = data.size; write(n); write(n shr 8); write(0); write(0)
        ascii(name); data.forEach(::write)
    }
    private fun OutputStream.remote(name: String, vararg data: Int) { ascii(name); write(data.size); write(0); data.forEach(::write) }
    private fun OutputStream.remoteMode() = ascii("\u001b(R\u0008\u0000\u0000REMOTE1")
    private fun OutputStream.leaveRemoteMode() = ascii("\u001b\u0000\u0000\u0000")
    private fun two(v: Int) = intArrayOf(v shr 8 and 255, v and 255)
    private fun four(v: Int) = two(v shr 16) + two(v)

    override fun begin(out: OutputStream, setup: PrintSetup) {
        // Leave the mode in which data travels in packets, then say hello.
        out.ascii("\u0000\u0000\u0000\u001b\u0001@EJL 1284.4\n@EJL     \n\u001b@")
        out.remoteMode()
        // The time of the job is optional. This is what the original sends when it has no clock.
        out.remote("TI", 0, 0x07, 0x6c, 1, 1, 1, 1, 1)
        out.remote("JS", 0, 0, 0, 0)
        out.remote("JH", 0, 0, 0, 0, 0, 0, *"ESCPRLib".map { it.code }.toIntArray())
        out.remote("HD", 0, 3, 4)
        out.remote("PP", 0, 1, 0xff) // Whichever tray has paper.
        out.remote("US", 0, 5, 0); out.remote("US", 0, 8, 0) // Not the quiet, slow mode.
        out.leaveRemoteMode()
        out.ascii("\u001b(R\u0006\u0000\u0000ESCPR")
        // Plain paper, quality, colour or grey, brightness, contrast, saturation, RGB lines, no palette.
        out.command('q', "setq", 0, if (setup.fine) 2 else 1, if (setup.colour) 0 else 1, 0, 0, 0, 0, 0, 0)
        out.command('q', "seti", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val (w, h) = dots(setup.paper)
        out.command('j', "setj", *four(w), *four(h), *two(MARGIN), *two(MARGIN), *four(w - 2 * MARGIN), *four(h - 2 * MARGIN), 0, 0)
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val (w, h) = dots(setup.paper)
        val width = w - 2 * MARGIN; val height = h - 2 * MARGIN
        check(page.width == width && page.height == height) { "${page.width}x${page.height}" }
        out.command('p', "sttp")
        out.command('p', "setn", left.coerceIn(0, 2))
        val row = ByteArray(page.stride)
        val rgb = if (page.channels == 3) row else ByteArray(width * 3)
        val packed = ByteArray(width * 3 + 200)
        val head = byteArrayOf(0x1b, 'd'.code.toByte(), 0, 0, 0, 0, 'd'.code.toByte(), 's'.code.toByte(), 'n'.code.toByte(), 'd'.code.toByte(), 0, 0, 0, 0, 0, 0, 0)
        for (y in 0 until height) {
            page.read(row)
            if (row.all { it == WHITE }) continue
            if (rgb !== row) for (x in 0 until width) { val v = row[x]; rgb[x * 3] = v; rgb[x * 3 + 1] = v; rgb[x * 3 + 2] = v }
            val size = pack(rgb, width, packed)
            val n = if (size < 0) rgb.size else size
            val total = 7 + n
            head[2] = total.toByte(); head[3] = (total shr 8).toByte(); head[4] = (total shr 16).toByte()
            head[12] = (y shr 8).toByte(); head[13] = y.toByte()
            head[14] = if (size < 0) 0 else 1
            head[15] = (n shr 8).toByte(); head[16] = n.toByte()
            out.write(head)
            out.write(if (size < 0) rgb else packed, 0, n)
        }
        out.command('p', "endp", 0)
    }

    /** Repeats of whole pixels. Returns the packed size, or -1 when packing does not make the line smaller. */
    private fun pack(src: ByteArray, pixels: Int, dst: ByteArray): Int {
        fun same(a: Int, b: Int) = src[a * 3] == src[b * 3] && src[a * 3 + 1] == src[b * 3 + 1] && src[a * 3 + 2] == src[b * 3 + 2]
        val limit = pixels * 3
        var at = 0; var o = 0
        while (at < pixels) {
            var run = 1
            if (at + 1 < pixels && same(at, at + 1)) {
                run = 2
                while (at + run < pixels && run < 129 && same(at + run - 1, at + run)) run++
                if (o + 4 > limit) return -1
                dst[o] = (257 - run).toByte()
                dst[o + 1] = src[at * 3]; dst[o + 2] = src[at * 3 + 1]; dst[o + 3] = src[at * 3 + 2]
                o += 4
            } else {
                while (at + run + 1 < pixels && run < 128 && !same(at + run, at + run + 1)) run++
                if (o + 1 + run * 3 > limit) return -1
                dst[o] = (run - 1).toByte()
                System.arraycopy(src, at * 3, dst, o + 1, run * 3)
                o += 1 + run * 3
            }
            at += run
        }
        return o
    }

    override fun end(out: OutputStream, setup: PrintSetup) {
        out.command('j', "endj")
        out.ascii("\u001b@")
        out.remoteMode(); out.remote("JE", 0); out.leaveRemoteMode()
    }
}
