package phoneprint.driver

import phoneprint.raster.Dither
import phoneprint.raster.Media
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.DataOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The small HP LaserJets that leave the work to the computer: pages are JBIG pictures in one of two wrappings.
 *
 * HP does not publish these. This follows foo2zjs and foo2xqx by Rick Richardson (GPL-2.0-or-later), used with these
 * printers on Linux for years, and HpTest checks that the bytes are the same. Two-sided printing is left out: these
 * printers want the pages in a different order, and only one of them can do it.
 */
abstract class HpHostLaser : Driver {
    /** The unprintable edge in dots at 600 dpi. */
    protected abstract fun edge(paper: Paper): Pair<Int, Int>
    protected abstract fun startDocument(out: DataOutputStream)
    protected abstract fun startPage(out: DataOutputStream, setup: PrintSetup, code: Int, width: Int, padded: Int, height: Int)
    protected abstract fun picture(out: DataOutputStream, header: ByteArray, data: ByteArray, length: Int, first: Boolean, last: Boolean)
    protected abstract fun endPage(out: DataOutputStream)
    protected abstract fun endDocument(out: DataOutputStream)

    protected open val movable get() = true

    /** Changed by the tests. */
    internal var clock = { SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).format(Date()) }

    private fun sheet(p: Paper) = when (p) {
        Paper.LETTER -> Triple(1, 5100, 6600)
        Paper.LEGAL -> Triple(5, 5100, 8400)
        Paper.A5 -> Triple(11, 3496, 4960)
        else -> Triple(9, 4960, 7016)
    }

    override fun media(setup: PrintSetup): Media {
        val (_, w, h) = sheet(setup.paper); val (x, y) = edge(setup.paper)
        return exactMedia(setup.paper, 600, x, y, w - 2 * x, h - 2 * y)
    }

    override fun begin(out: OutputStream, setup: PrintSetup) {
        out.ascii("$UEL@PJL JOB\n@PJL SET JAMRECOVERY=OFF\n@PJL SET DENSITY=3\n@PJL SET ECONOMODE=OFF\n@PJL SET RET=MEDIUM\n@PJL INFO STATUS\n")
        out.ascii("@PJL USTATUS DEVICE = ON\n@PJL USTATUS JOB = ON\n@PJL USTATUS PAGE = ON\n@PJL USTATUS TIMED = 30\n@PJL SET JOBATTR=\"JobAttr4=${clock()}\"\u0000$UEL")
        startDocument(DataOutputStream(out))
    }

    override fun page(out: OutputStream, setup: PrintSetup, media: Media, page: Page, number: Int, left: Int) {
        val o = DataOutputStream(out)
        val padded = (page.width + 127) and 127.inv()
        val grey = ByteArray(page.width)
        val bits = ByteArray(padded / 8)
        val dither = Dither(page.width)
        val piece = ByteArray(PIECE)
        var used = 0
        var first = true
        lateinit var header: ByteArray
        // Sent in pieces of 64 kB: "the printer does strange things otherwise". The last one must be known as such.
        val jbig = Jbig(padded, page.height, movable) { data, length ->
            var at = 0
            while (at < length) {
                if (used == PIECE) { picture(o, header, piece, used, first, false); first = false; used = 0 }
                val n = minOf(length - at, PIECE - used)
                System.arraycopy(data, at, piece, used, n)
                at += n; used += n
            }
        }
        header = jbig.header
        startPage(o, setup, sheet(setup.paper).first, page.width, padded, page.height)
        val exact = ByteArray((page.width + 7) / 8)
        repeat(page.height) {
            page.read(grey)
            val any = dither.line(grey, exact, page.white)
            System.arraycopy(exact, 0, bits, 0, exact.size)
            jbig.line(bits, !any)
        }
        picture(o, header, piece, used, first, true)
        endPage(o)
    }

    override fun end(out: OutputStream, setup: PrintSetup) {
        endDocument(DataOutputStream(out))
        out.ascii("$UEL@PJL EOJ\n$UEL")
    }

    private companion object { const val PIECE = 65536 }
}

/** LaserJet 1018, 1020, 1022, M1319, P2035, and in a later form P1102, M12, P1566 and P1606. */
object HpZjs : HpHostLaser() {
    override fun edge(paper: Paper) = 96 to 96

    /** The later models want a few things written differently. */
    private val later = Regex("P1102|P1106|P1108|P1109|P1566|P1606|M12[aw]?\\b", RegexOption.IGNORE_CASE)
    private var pro = false
    override val movable get() = !pro

    override fun begin(out: OutputStream, setup: PrintSetup) { pro = later.containsMatchIn(setup.model); super.begin(out, setup) }

    private fun DataOutputStream.chunk(type: Int, items: Int, size: Int, extra: Int) { writeInt(16 + size); writeInt(type); writeInt(items); writeShort(extra); writeShort(0x5a5a) }
    private fun DataOutputStream.items(type: Int, extra: Int?, vararg v: Pair<Int, Int>) {
        chunk(type, v.size, v.size * 12, extra ?: (v.size * 12))
        for ((item, value) in v) { writeInt(12); writeShort(item); writeByte(1); writeByte(0); writeInt(value) }
    }

    override fun startDocument(out: DataOutputStream) {
        out.ascii("JZJZ")
        if (pro) out.items(0, null, 1 to 0, 2 to 1) else out.items(0, 0x24, 1 to 0, 2 to 1, 0 to 0)
    }

    override fun startPage(out: DataOutputStream, setup: PrintSetup, code: Int, width: Int, padded: Int, height: Int) {
        val picture = arrayOf(17 to width, 18 to height, 16 to 1, 12 to width, 13 to height, 7 to 1, 8 to 600, 9 to 600)
        val paper = arrayOf(5 to 7, 4 to 1, 3 to code, 6 to 1)
        if (pro) out.items(2, null, *picture, 22 to 1, *paper) else out.items(2, 0x9c, 23 to 0, *picture, *paper)
    }

    override fun picture(out: DataOutputStream, header: ByteArray, data: ByteArray, length: Int, first: Boolean, last: Boolean) {
        if (first) { out.chunk(4, 0, header.size, 0); out.write(header) }
        val pad = if (last) 16 + (length + 3) / 4 * 4 - length else 0
        out.chunk(5, 0, length + pad, 0)
        out.write(data, 0, length)
        repeat(pad) { out.write(0) }
    }

    override fun endPage(out: DataOutputStream) { out.chunk(6, 0, 0, 0); out.chunk(3, 0, 0, 0) }
    override fun endDocument(out: DataOutputStream) = out.chunk(1, 0, 0, 0)
}

/** LaserJet P1005 to P1008, P1505, P2014, M1005, M1120, M1132, M1212 and relatives. */
object HpXqx : HpHostLaser() {
    override fun edge(paper: Paper) = when (paper) { Paper.LEGAL -> 88 to 96; Paper.A5 -> 96 to 96; else -> 88 to 84 }

    private const val END = 0x80000001.toInt()
    private const val SIZE = 0x80000000.toInt()
    private const val MARK = 0xdeadbeef.toInt()

    private fun DataOutputStream.items(type: Int, vararg v: Pair<Int, Int>) {
        writeInt(type); writeInt(v.size)
        for ((item, value) in v) { writeInt(item); writeInt(4); writeInt(value) }
    }

    override fun startDocument(out: DataOutputStream) {
        out.ascii(",XQX")
        out.items(1, SIZE to 84, 0x10000005 to 1, 0x10000001 to 0, 0x10000002 to 0, 0x10000000 to 0, 0x10000003 to 1, END to MARK)
    }

    override fun startPage(out: DataOutputStream, setup: PrintSetup, code: Int, width: Int, padded: Int, height: Int) = out.items(
        3, SIZE to 180, 0x20000005 to 1, 0x20000006 to 7, 0x20000000 to 1, 0x20000007 to 1, 0x20000008 to 600, 0x20000009 to 600,
        0x2000000d to padded, 0x2000000e to height, 0x2000000a to 1, 0x2000000f to width, 0x20000010 to height, 0x20000011 to 0, 0x20000001 to code, END to MARK,
    )

    override fun picture(out: DataOutputStream, header: ByteArray, data: ByteArray, length: Int, first: Boolean, last: Boolean) {
        out.writeInt(5); out.writeInt(4)
        for ((item, value) in listOf(SIZE to if (first) 64 else 48, 0x40000000 to 0)) { out.writeInt(item); out.writeInt(4); out.writeInt(value) }
        if (first) { out.writeInt(0x40000002); out.writeInt(20); out.write(header) } else { out.writeInt(0x40000003); out.writeInt(4); out.writeInt(1) }
        out.writeInt(END); out.writeInt(4); out.writeInt(MARK)
        out.writeInt(7); out.writeInt(length); out.write(data, 0, length)
        out.items(6)
    }

    override fun endPage(out: DataOutputStream) = out.items(4)
    override fun endDocument(out: DataOutputStream) = out.items(2)
}
