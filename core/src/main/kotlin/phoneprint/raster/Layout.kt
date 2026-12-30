package phoneprint.raster

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Paper in hundredths of a millimetre, which is what IPP uses. */
data class Paper(val name: String, val label: String, val width: Int, val height: Int) {
    companion object {
        val A4 = Paper("iso_a4_210x297mm", "A4", 21000, 29700)
        val LETTER = Paper("na_letter_8.5x11in", "Letter", 21590, 27940)
        val LEGAL = Paper("na_legal_8.5x14in", "Legal", 21590, 35560)
        val A5 = Paper("iso_a5_148x210mm", "A5", 14800, 21000)
        val SHEETS = listOf(A4, LETTER, LEGAL, A5)

        /** Till roll. The length is a page limit: blank space at the end is not printed. */
        val ROLL_80 = Paper("om_roll-80mm_80x297mm", "Roll, 80 mm", 8000, 29700)
        val ROLL_58 = Paper("om_roll-58mm_58x210mm", "Roll, 58 mm", 5800, 21000)
        val ROLLS = listOf(ROLL_80, ROLL_58)

        fun find(name: String?) = (SHEETS + ROLLS).firstOrNull { it.name == name }
    }
}

/** Where a printer can put ink: the paper, minus margins, all in hundredths of a millimetre. */
data class Media(val paper: Paper, val left: Int, val top: Int, val right: Int, val bottom: Int, val dpi: Int) {
    private fun px(v: Int) = (v * dpi / 2540.0).roundToInt()
    val x get() = px(left)
    val y get() = px(top)
    val width get() = px(paper.width - left - right)
    val height get() = px(paper.height - top - bottom)
    val fullWidth get() = px(paper.width)
    val fullHeight get() = px(paper.height)
}

/**
 * Puts a page of any size and resolution onto the paper that is really in the printer.
 *
 * Same size: drawn exactly in place. Larger: shrunk to fit, so an A4 page prints on Letter instead of
 * stopping the printer with "load A4". Smaller: kept at its real size in the middle, or enlarged when [fill].
 */
class FittedPage(private val source: Page, media: Media, private val colour: Boolean, fill: Boolean = false) :
    Page(media.width, media.height, media.dpi, media.dpi, if (colour) 3 else 1) {

    private val left: Int
    private val top: Int
    private val drawnWidth: Int
    private val drawnHeight: Int
    private val input = ByteArray(source.stride)
    private val line = ByteArray(source.width * channels)
    private val spans: IntArray?
    private val direct: Boolean
    private var y = 0
    private var taken = 0
    private var sums = IntArray(0)
    private var scaled = ByteArray(0)
    private var lastFrom = -1
    private var lastTo = -1
    /** Whether [line] and what was drawn from it are white. */
    private var lineWhite = false
    private var drawnWhite = false

    init {
        val realWidth = source.width.toDouble() / source.dpiX * media.dpi
        val realHeight = source.height.toDouble() / source.dpiY * media.dpi
        // Page sizes are rounded to pixels in different ways, so allow a little before calling it "larger".
        val slack = 1.012
        val fits = realWidth <= media.fullWidth * slack && realHeight <= media.fullHeight * slack
        val scale = if (fits && !fill) 1.0 else min(media.fullWidth / realWidth, media.fullHeight / realHeight)
        val exact = scale == 1.0 && source.dpiX == media.dpi && source.dpiY == media.dpi
        drawnWidth = if (exact) source.width else max(1, (realWidth * scale).roundToInt())
        drawnHeight = if (exact) source.height else max(1, (realHeight * scale).roundToInt())
        fun offset(drawn: Int, full: Int) = if (abs(drawn - full) <= full * 0.012) 0 else (full - drawn) / 2
        left = offset(drawnWidth, media.fullWidth) - media.x
        top = offset(drawnHeight, media.fullHeight) - media.y
        direct = drawnWidth == source.width && drawnHeight == source.height
        spans = if (direct) null else IntArray(drawnWidth + 1) { (it.toLong() * source.width / drawnWidth).toInt() }
        if (!direct) { sums = IntArray(source.width * channels); scaled = ByteArray(drawnWidth * channels) }
        // The strip above the printable area is not printed.
        while (top + taken < 0 && taken < drawnHeight) drawLine(taken++)
    }

    override fun read(row: ByteArray) {
        val at = y++ - top
        if (at < 0 || at >= drawnHeight) { row.fill(-1); white = true; return }
        val drawn = drawLine(at)
        taken = at + 1
        white = drawnWhite
        if (white) { row.fill(-1); return }
        val skip = max(0, -left)
        val start = max(0, left)
        val count = min(drawnWidth - skip, width - start)
        if (count <= 0) { row.fill(-1); return }
        row.fill(-1, 0, start * channels)
        System.arraycopy(drawn, skip * channels, row, start * channels, count * channels)
        row.fill(-1, (start + count) * channels, row.size)
    }

    private fun drawLine(at: Int): ByteArray {
        if (direct) { sourceLine(); drawnWhite = lineWhite; return line }
        val from = (at.toLong() * source.height / drawnHeight).toInt()
        val to = max(from + 1, ((at + 1L) * source.height / drawnHeight).toInt())
        if (from == lastFrom && to == lastTo) return scaled // Enlarging: the same source line again.
        val rows = to - from
        // When enlarging, `from` can still be the line read last time.
        val line = line; val sums = sums; val scaled = scaled
        var blank = 0 // White lines so far, as long as there are no others.
        for (r in from until to) {
            if (r >= lastTo) sourceLine()
            if (lineWhite && blank == r - from) { blank++; continue }
            if (blank == r - from) sums.fill(255 * blank)
            for (i in line.indices) sums[i] += line[i].toInt() and 255
        }
        lastFrom = from; lastTo = to
        drawnWhite = blank == rows
        if (drawnWhite) return scaled // Not looked at.
        val s = spans!!
        for (x in 0 until drawnWidth) {
            val a = s[x]; val b = max(a + 1, s[x + 1])
            val n = (b - a) * rows
            for (c in 0 until channels) {
                var sum = 0
                for (i in a until b) sum += sums[i * channels + c]
                scaled[x * channels + c] = (sum / n).toByte()
            }
        }
        return scaled
    }

    /** Reads one line, changed to grey or RGB as the printer needs. */
    private fun sourceLine() {
        if (source.channels == channels) { source.read(line); lineWhite = source.white; return }
        source.read(input)
        val before = lineWhite
        lineWhite = source.white
        if (lineWhite) { if (!before) line.fill(-1); return }
        val line = line; val input = input
        if (colour) for (x in 0 until source.width) { val v = input[x]; line[x * 3] = v; line[x * 3 + 1] = v; line[x * 3 + 2] = v }
        else for (x in 0 until source.width) {
            line[x] = ((input[x * 3].toInt() and 255) * 77 + (input[x * 3 + 1].toInt() and 255) * 150 + (input[x * 3 + 2].toInt() and 255) * 29 shr 8).toByte()
        }
    }
}

/**
 * Turns grey into black dots. Error diffusion, going left then right, so that text stays sharp and
 * photos keep their shades. Nearly white stays clean, nearly black stays solid.
 */
class Dither(private val width: Int) {
    private var errors = IntArray(width + 2)
    private var next = IntArray(width + 2)
    private var leftToRight = true

    /** Writes one bit per pixel to [bits], 1 is black. Returns false when the line is all white. [white]: it is known to be. */
    fun line(grey: ByteArray, bits: ByteArray, white: Boolean = false): Boolean {
        bits.fill(0)
        if (white) { errors.fill(0); leftToRight = !leftToRight; return false }
        val errors = errors; val next = next
        next.fill(0)
        var any = false
        var x = if (leftToRight) 0 else width - 1
        val step = if (leftToRight) 1 else -1
        repeat(width) {
            val g = grey[x].toInt() and 255
            if (g >= 250) { /* white paper: drop the error, or stray dots appear */ }
            else if (g <= 8) { bits[x shr 3] = (bits[x shr 3].toInt() or (0x80 ushr (x and 7))).toByte(); any = true }
            else {
                val v = g * 16 + errors[x + 1]
                val black = v < 2040
                if (black) { bits[x shr 3] = (bits[x shr 3].toInt() or (0x80 ushr (x and 7))).toByte(); any = true }
                val e = if (black) v else v - 4080
                errors[x + 1 + step] += e * 7 / 16
                next[x + 1 - step] += e * 3 / 16
                next[x + 1] += e * 5 / 16
                next[x + 1 + step] += e / 16
            }
            x += step
        }
        this.errors = next; this.next = errors
        leftToRight = !leftToRight
        return any
    }
}
