package phoneprint.raster

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** The document is broken, or bigger than we allow. The message is shown to people. */
class DocumentException(message: String) : IOException(message)

/** One page, read from top to bottom. [channels] is 1 for grey (0 is black) or 3 for RGB, one byte each. */
abstract class Page(val width: Int, val height: Int, val dpiX: Int, val dpiY: Int, val channels: Int) {
    val stride get() = width * channels
    /** Fills [row] with the next line. Called exactly [height] times at most. */
    abstract fun read(row: ByteArray)
}

/** A document as a series of pages. Ask for the next page only when done with the last one. */
interface PageSource : Closeable {
    fun next(): Page?
    /** How many pages there are in all, if that is known without reading them. */
    val count: Int? get() = null
}

object Limits {
    const val MAX_SIDE = 15_000            // 25 inches at 600 dpi
    const val MAX_PIXELS = 110_000_000L    // A3 at 600 dpi is 69 million
    const val MAX_PAGES = 500

    fun check(width: Long, height: Long, dpiX: Long, dpiY: Long) {
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || width * height > MAX_PIXELS) throw DocumentException("The page size is not possible")
        if (dpiX !in 30..2400 || dpiY !in 30..2400) throw DocumentException("The print resolution is not possible")
    }
}

/** What both raster formats share: rows packed as repeats, and a page that must be finished before the next. */
abstract class RasterReader(input: InputStream) : PageSource {
    protected val input = DataInputStream(input.buffered(64 * 1024))
    private var current: PackedPage? = null
    private var pages = 0

    protected abstract fun header(): PackedPage?

    override fun next(): Page? = try {
        current?.skipRest()
        val p = header()
        if (p != null && ++pages > Limits.MAX_PAGES) throw DocumentException("The document has more than ${Limits.MAX_PAGES} pages")
        current = p
        p
    } catch (e: EOFException) {
        throw DocumentException("The document ended early")
    }

    override fun close() = input.close()

    /** [bytesPerPixel] is the size of the unit that repeats. [blank] is the value of white paper. */
    protected inner class PackedPage(
        width: Int, height: Int, dpiX: Int, dpiY: Int, channels: Int,
        private val bytesPerPixel: Int, lineBytes: Int, private val blank: Byte, private val clearCode: Boolean,
        private val convert: (line: ByteArray, row: ByteArray) -> Unit,
    ) : Page(width, height, dpiX, dpiY, channels) {
        private val line = ByteArray(lineBytes)
        private val unpacked = ByteArray(width * channels)
        private var repeats = 0
        private var rowsRead = 0

        override fun read(row: ByteArray) {
            advance()
            System.arraycopy(unpacked, 0, row, 0, unpacked.size)
        }

        fun skipRest() { while (rowsRead < height) advance() }

        private fun advance() {
            if (rowsRead >= height) throw IllegalStateException("page is finished")
            try {
                if (repeats == 0) {
                    repeats = input.readUnsignedByte() + 1
                    unpack()
                    convert(line, unpacked)
                }
            } catch (e: EOFException) {
                throw DocumentException("The document ended early")
            }
            repeats--
            rowsRead++
        }

        private fun unpack() {
            var at = 0
            while (at < line.size) {
                val code = input.readUnsignedByte()
                if (code == 128 && clearCode) { line.fill(blank, at, line.size); return }
                if (code < 128) {
                    val end = at + (code + 1) * bytesPerPixel
                    if (end > line.size) throw DocumentException("The document is damaged")
                    input.readFully(line, at, bytesPerPixel)
                    // Copy the pixel forward over the whole run.
                    for (i in at + bytesPerPixel until end) line[i] = line[i - bytesPerPixel]
                    at = end
                } else {
                    val end = at + (257 - code) * bytesPerPixel
                    if (end > line.size) throw DocumentException("The document is damaged")
                    input.readFully(line, at, end - at)
                    at = end
                }
            }
        }
    }

    protected companion object Convert {
        val copy = { line: ByteArray, row: ByteArray -> System.arraycopy(line, 0, row, 0, row.size) }
        val invert = { line: ByteArray, row: ByteArray -> for (i in row.indices) row[i] = (255 - (line[i].toInt() and 255)).toByte() }
        val bitsBlack = { line: ByteArray, row: ByteArray -> for (i in row.indices) row[i] = if (line[i shr 3].toInt() shr (7 - (i and 7)) and 1 == 1) 0 else -1 }
        val bitsWhite = { line: ByteArray, row: ByteArray -> for (i in row.indices) row[i] = if (line[i shr 3].toInt() shr (7 - (i and 7)) and 1 == 1) -1 else 0 }
        val cmyk = { line: ByteArray, row: ByteArray ->
            var s = 0; var d = 0
            while (d < row.size) {
                val k = 255 - (line[s + 3].toInt() and 255)
                for (c in 0..2) row[d + c] = ((255 - (line[s + c].toInt() and 255)) * k / 255).toByte()
                s += 4; d += 3
            }
        }
        val high16 = { line: ByteArray, row: ByteArray -> for (i in row.indices) row[i] = line[i * 2] }
    }
}

/** PWG Raster, PWG 5102.4. Sent by Android, Windows, Linux and ChromeOS. */
class PwgReader(input: InputStream) : RasterReader(input) {
    init {
        val magic = ByteArray(4)
        try { this.input.readFully(magic) } catch (e: EOFException) { throw DocumentException("The document is empty") }
        if (String(magic, Charsets.ISO_8859_1) != "RaS2") throw DocumentException("This is not a PWG Raster document")
    }

    override fun header(): PackedPage? {
        val h = ByteArray(1796)
        val first = input.read()
        if (first < 0) return null
        h[0] = first.toByte()
        input.readFully(h, 1, h.size - 1)
        fun u32(at: Int) = ((h[at].toLong() and 255) shl 24) or ((h[at + 1].toLong() and 255) shl 16) or ((h[at + 2].toLong() and 255) shl 8) or (h[at + 3].toLong() and 255)
        val dpiX = u32(276); val dpiY = u32(280)
        val width = u32(372); val height = u32(376)
        val bitsPerColor = u32(384).toInt(); val bitsPerPixel = u32(388).toInt()
        val bytesPerLine = u32(392); val order = u32(396); val space = u32(400).toInt()
        Limits.check(width, height, dpiX, dpiY)
        if (order != 0L) throw DocumentException("This kind of PWG Raster is not supported")
        if (bytesPerLine != (width * bitsPerPixel + 7) / 8) throw DocumentException("The document is damaged")
        val black = space == 3
        val grey = space == 0 || space == 18
        val rgb = space == 1 || space == 19 || space == 20
        val w = width.toInt()
        fun page(channels: Int, unit: Int, blank: Int, convert: (ByteArray, ByteArray) -> Unit) =
            PackedPage(w, height.toInt(), dpiX.toInt(), dpiY.toInt(), channels, unit, bytesPerLine.toInt(), blank.toByte(), false, convert)
        return when {
            bitsPerPixel == 1 && black -> page(1, 1, 0, bitsBlack)
            bitsPerPixel == 1 && grey -> page(1, 1, 255, bitsWhite)
            bitsPerPixel == 8 && black -> page(1, 1, 0, invert)
            bitsPerPixel == 8 && grey -> page(1, 1, 255, copy)
            bitsPerPixel == 24 && rgb -> page(3, 3, 255, copy)
            bitsPerPixel == 16 && bitsPerColor == 16 && grey -> page(1, 2, 255, high16)
            bitsPerPixel == 48 && rgb -> page(3, 6, 255, high16)
            bitsPerPixel == 32 && space == 6 -> page(3, 4, 0, cmyk)
            else -> throw DocumentException("This kind of PWG Raster is not supported ($bitsPerPixel bits, colour space $space)")
        }
    }
}

/** Apple Raster, also called URF. Sent by iPhones, iPads and Macs. */
class UrfReader(input: InputStream) : RasterReader(input) {
    init {
        val magic = ByteArray(8)
        try {
            this.input.readFully(magic)
            // The page count. Some senders write 0 when they do not know it, so it is not trusted.
            this.input.readInt()
        } catch (e: EOFException) { throw DocumentException("The document is empty") }
        if (String(magic, 0, 7, Charsets.ISO_8859_1) != "UNIRAST") throw DocumentException("This is not an Apple Raster document")
    }

    override fun header(): PackedPage? {
        val bits = input.read()
        if (bits < 0) return null
        val h = ByteArray(31)
        input.readFully(h)
        fun u32(at: Int) = ((h[at - 1].toLong() and 255) shl 24) or ((h[at].toLong() and 255) shl 16) or ((h[at + 1].toLong() and 255) shl 8) or (h[at + 2].toLong() and 255)
        val space = h[0].toInt()
        val width = u32(12); val height = u32(16); val dpi = u32(20)
        Limits.check(width, height, dpi, dpi)
        val w = width.toInt()
        fun page(channels: Int, unit: Int, blank: Int, convert: (ByteArray, ByteArray) -> Unit) =
            PackedPage(w, height.toInt(), dpi.toInt(), dpi.toInt(), channels, unit, w * unit, blank.toByte(), true, convert)
        val grey = space == 0 || space == 4
        val rgb = space == 1 || space == 3 || space == 5
        return when {
            bits == 8 && grey -> page(1, 1, 255, copy)
            bits == 24 && rgb -> page(3, 3, 255, copy)
            bits == 16 && grey -> page(1, 2, 255, high16)
            bits == 48 && rgb -> page(3, 6, 255, high16)
            bits == 32 && space == 6 -> page(3, 4, 0, cmyk)
            else -> throw DocumentException("This kind of Apple Raster is not supported ($bits bits, colour space $space)")
        }
    }
}
