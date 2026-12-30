package phoneprint.driver

/**
 * Packs a black and white picture as JBIG (ITU-T T.82), one line at a time, in the one form that small HP lasers read:
 * one layer, two-line template, stripes of 128 lines, repeated lines skipped.
 *
 * Follows jbigkit by Markus Kuhn (https://www.cl.cam.ac.uk/~mgk25/jbigkit/, GPL-2.0-or-later) closely enough to give
 * the same bytes. [movable] lets the template follow regular dot patterns, which not every printer takes. [sink] gets the packed data in pieces, after [header] has been written.
 */
internal class Jbig(private val width: Int, private val height: Int, private val movable: Boolean = true, private val sink: (ByteArray, Int) -> Unit) {
    init { require(width % 8 == 0) }
    private val across = width / 8

    val header: ByteArray = ByteArray(20).also { h ->
        fun put(at: Int, v: Int) { for (i in 0..3) h[at + i] = (v ushr (24 - 8 * i)).toByte() }
        h[2] = 1; put(4, width); put(8, height); put(12, STRIPE)
        h[16] = if (movable) REACH.toByte() else 0; h[18] = 3; h[19] = 0x5c
    }

    // The packed stripe so far.
    private var buffer = ByteArray(32 * 1024)
    private var used = 0
    private fun put(b: Int) { if (used == buffer.size) buffer = buffer.copyOf(used * 2); buffer[used++] = b.toByte() }

    // The arithmetic coder.
    private val states = ByteArray(1024)
    private var a = 0
    private var c = 0
    private var waiting = 0
    private var bitsLeft = 0
    private var held = 0

    private fun startCoder() { c = 0; a = 0x10000; waiting = 0; bitsLeft = 11; held = -1 }

    private fun code(context: Int, pixel: Int) {
        val s = states[context].toInt()
        val state = s and 0x7f
        val less = SIZE[state]
        a -= less
        if ((s shr 7 and 1) != pixel) {
            if (a >= less) { c += a; a = less }
            states[context] = ((s and 0x80) xor AFTER_LESS[state]).toByte()
        } else {
            if (a >= 0x8000) return
            if (a < less) { c += a; a = less }
            states[context] = ((s and 0x80) or AFTER_MORE[state]).toByte()
        }
        do {
            a = a shl 1; c = c shl 1
            if (--bitsLeft == 0) {
                val out = c ushr 19
                if (out > 0xff) {
                    if (held >= 0) { put(++held); if (held == 0xff) put(0) }
                    while (waiting > 0) { put(0); waiting-- }
                    held = out and 0xff
                } else if (out == 0xff) waiting++
                else {
                    if (held >= 0) put(held)
                    while (waiting > 0) { put(0xff); put(0); waiting-- }
                    held = out
                }
                c = c and 0x7ffff
                bitsLeft = 8
            }
        } while (a < 0x8000)
    }

    private fun endCoder() {
        val top = (a - 1 + c) and 0xffff0000.toInt()
        var end = (if (top < c) top + 0x8000 else top).toLong() shl bitsLeft
        if (end and 0xf8000000L != 0L) {
            if (held >= 0) { put(held + 1); if (held + 1 == 0xff) put(0) }
            if (end and 0x7fff800L != 0L) while (waiting > 0) { put(0); waiting-- }
        } else {
            if (held >= 0) put(held)
            while (waiting > 0) { put(0xff); put(0); waiting-- }
        }
        if (end and 0x7fff800L != 0L) {
            val one = (end shr 19 and 0xff).toInt(); put(one); if (one == 0xff) put(0)
            if (end and 0x7f800L != 0L) { val two = (end shr 11 and 0xff).toInt(); put(two); if (two == 0xff) put(0) }
        }
        while (used > 0 && buffer[used - 1] == 0.toByte()) used--
        if (used > 0 && buffer[used - 1] == 0xff.toByte()) put(0)
    }

    // The picture. The template has one movable pixel, which helps with regular dot patterns.
    private var above = ByteArray(across)
    private var aboveWhite = true
    private var y = 0
    private var moved = 0
    private var wasSame = false
    private val hits = IntArray(REACH + 1)
    private var seen = 0
    private var decided = false
    private var moveTo = -1

    /** Adds the next line. 1 is black. The array may be used again by the caller. [white]: it has no black at all. */
    fun line(bits: ByteArray, white: Boolean = false) {
        if (y % STRIPE == 0) { startCoder(); hits.fill(0); seen = 0; decided = !movable; moveTo = -1 }
        if (!decided && seen > 2048) { decide(); decided = true }
        var same = true
        if (!white || !aboveWhite) for (i in 0 until across) if (bits[i] != above[i]) { same = false; break }
        aboveWhite = white
        code(REPEAT, if (same == wasSame) 1 else 0)
        wasSame = same
        if (!same) { if (moved == 0 && decided) plain(bits) else pixels(bits); System.arraycopy(bits, 0, above, 0, across) }
        y++
        if (y % STRIPE == 0 || y == height) endStripe()
    }

    /** The same as [pixels] for the usual case, with the coder's quick way out written in: 9 of 10 dots need no more. */
    private fun plain(bits: ByteArray) {
        val above = above; val states = states; val sizes = SIZE
        val last = across - 1
        var here = 0
        var up = (above[0].toInt() and 255) shl 8
        var a = a
        for (i in 0..last) {
            here = here or (bits[i].toInt() and 255)
            if (i < last) up = up or (above[i + 1].toInt() and 255)
            var n = 8
            while (n-- > 0) {
                here = here shl 1; up = up shl 1
                val pixel = here shr 8 and 1
                val context = (up shr 10 and 0x3f0) or (here shr 9 and 0xf)
                val s = states[context].toInt()
                val rest = a - sizes[s and 0x7f]
                if (rest >= 0x8000 && (s shr 7 and 1) == pixel) { a = rest; continue }
                this.a = a
                code(context, pixel)
                a = this.a
            }
        }
        this.a = a
    }

    private fun pixels(bits: ByteArray) {
        var here = 0
        var up = (above[0].toInt() and 255) shl 8
        var x = 0
        for (i in 0 until across) {
            here = here or (bits[i].toInt() and 255)
            if (i < across - 1) up = up or (above[i + 1].toInt() and 255)
            repeat(8) {
                here = here shl 1; up = up shl 1
                val pixel = here shr 8 and 1
                if (moved == 0) code((up shr 10 and 0x3f0) or (here shr 9 and 0xf), pixel)
                else {
                    val from = x - moved
                    val extra = if (from < 0) 0 else bits[from shr 3].toInt() shr (7 - (from and 7)) and 1
                    code((up shr 10 and 0x3e0) or (extra shl 4) or (here shr 9 and 0xf), pixel)
                }
                if (!decided && x >= REACH && x < width - 2) {
                    if ((up shr 14 and 1) == pixel) hits[0]++
                    for (t in 5..REACH) if ((here shr (8 + t) and 1) == pixel) hits[t]++
                    seen++
                }
                x++
            }
        }
    }

    private fun decide() {
        var best = 0
        var least = Int.MAX_VALUE; var most = 0
        for (t in 5..REACH) { if (hits[t] > most) most = hits[t]; if (hits[t] < least) least = hits[t]; if (hits[t] > hits[best]) best = t }
        val now = hits[moved]
        if (seen - most < seen shr 3 && most - now > seen - most && most - now > seen shr 4 &&
            most - (seen - now) > seen - most && most - (seen - now) > seen shr 4 && most - least > seen shr 2 &&
            (moved != 0 || maxOf(hits[0], most) - minOf(hits[0], least) > seen shr 3)) moveTo = best
    }

    private fun endStripe() {
        endCoder()
        put(0xff); put(2)
        if (moveTo >= 0) { moved = moveTo; put(0xff); put(6); repeat(4) { put(0) }; put(moved); put(0) }
        sink(buffer, used)
        used = 0
    }

    private companion object {
        const val STRIPE = 128
        const val REACH = 16
        const val REPEAT = 0x195

        val SIZE = intArrayOf(
            0x5a1d, 0x2586, 0x1114, 0x080b, 0x03d8, 0x01da, 0x00e5, 0x006f, 0x0036, 0x001a, 0x000d, 0x0006, 0x0003, 0x0001, 0x5a7f, 0x3f25,
            0x2cf2, 0x207c, 0x17b9, 0x1182, 0x0cef, 0x09a1, 0x072f, 0x055c, 0x0406, 0x0303, 0x0240, 0x01b1, 0x0144, 0x00f5, 0x00b7, 0x008a,
            0x0068, 0x004e, 0x003b, 0x002c, 0x5ae1, 0x484c, 0x3a0d, 0x2ef1, 0x261f, 0x1f33, 0x19a8, 0x1518, 0x1177, 0x0e74, 0x0bfb, 0x09f8,
            0x0861, 0x0706, 0x05cd, 0x04de, 0x040f, 0x0363, 0x02d4, 0x025c, 0x01f8, 0x01a4, 0x0160, 0x0125, 0x00f6, 0x00cb, 0x00ab, 0x008f,
            0x5b12, 0x4d04, 0x412c, 0x37d8, 0x2fe8, 0x293c, 0x2379, 0x1edf, 0x1aa9, 0x174e, 0x1424, 0x119c, 0x0f6b, 0x0d51, 0x0bb6, 0x0a40,
            0x5832, 0x4d1c, 0x438e, 0x3bdd, 0x34ee, 0x2eae, 0x299a, 0x2516, 0x5570, 0x4ca9, 0x44d9, 0x3e22, 0x3824, 0x32b4, 0x2e17, 0x56a8,
            0x4f46, 0x47e5, 0x41cf, 0x3c3d, 0x375e, 0x5231, 0x4c0f, 0x4639, 0x415e, 0x5627, 0x50e7, 0x4b85, 0x5597, 0x504f, 0x5a10, 0x5522, 0x59eb,
        )
        val AFTER_MORE = intArrayOf(
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 13, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32,
            33, 34, 35, 9, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 32,
            65, 66, 67, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 78, 79, 48, 81, 82, 83, 84, 85, 86, 87, 71, 89, 90, 91, 92, 93, 94, 86, 96,
            97, 98, 99, 100, 93, 102, 103, 104, 99, 106, 107, 103, 109, 107, 111, 109, 111,
        )
        val AFTER_LESS = intArrayOf(
            129, 14, 16, 18, 20, 23, 25, 28, 30, 33, 35, 9, 10, 12, 143, 36, 38, 39, 40, 42, 43, 45, 46, 48, 49, 51, 52, 54, 56, 57, 59, 60,
            62, 63, 32, 33, 165, 64, 65, 67, 68, 69, 70, 72, 73, 74, 75, 77, 78, 79, 48, 50, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 61, 61,
            193, 80, 81, 82, 83, 84, 86, 87, 87, 72, 72, 74, 74, 75, 77, 77, 208, 88, 89, 90, 91, 92, 93, 86, 216, 95, 96, 97, 99, 99, 93, 223,
            101, 102, 103, 104, 99, 105, 106, 107, 103, 233, 108, 109, 110, 111, 238, 112, 240,
        )
    }
}
