package phoneprint

import kotlin.math.abs

/**
 * A square code that phone cameras can read, for a web address (ISO/IEC 18004).
 * Only what an address needs: bytes, versions 1 to 25, error correction L.
 */
object Qr {
    /** For each version: how many blocks the data is split into, and how many check bytes each block gets. */
    private val BLOCKS = intArrayOf(1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12)
    private val CHECK = intArrayOf(7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26)
    private val DATA = IntArray(BLOCKS.size) { words(it + 1) - BLOCKS[it] * CHECK[it] }
    /** The longest text that fits, in bytes. */
    val LONGEST = DATA.last() - 3

    /** How many bytes fit on the squares that the fixed patterns leave free. */
    private fun words(version: Int): Int {
        val a = marks(version).size
        return ((16 * version + 128) * version + 64 - (if (a > 0) (25 * a - 10) * a - 55 else 0) - if (version > 6) 36 else 0) / 8
    }

    /** Where the small marks are, in both directions. */
    private fun marks(version: Int): List<Int> {
        if (version == 1) return emptyList()
        val a = version / 7 + 2
        val step = (version * 8 + a * 3 + 5) / (a * 4 - 4) * 2
        return listOf(6) + (a - 2 downTo 0).map { 10 + 4 * version - it * step }
    }

    /** True is a dark square. There must be a white border, four squares wide, around it. */
    fun encode(text: String): Array<BooleanArray> = drawings(text).minByOrNull(::penalty)!!

    /** All eight patterns that the standard allows. Any of them can be read. */
    internal fun drawings(text: String): List<Array<BooleanArray>> {
        val bytes = text.toByteArray()
        fun lengthBits(v: Int) = if (v < 9) 8 else 16
        val v = DATA.indices.indexOfFirst { DATA[it] * 8 >= 4 + lengthBits(it) + bytes.size * 8 }
        require(v >= 0) { "too long" }
        val bits = ArrayList<Boolean>()
        fun put(value: Int, n: Int) { for (i in n - 1 downTo 0) bits += value shr i and 1 == 1 }
        put(4, 4); put(bytes.size, lengthBits(v)); bytes.forEach { put(it.toInt() and 255, 8) }
        repeat(minOf(4, DATA[v] * 8 - bits.size)) { bits += false }
        while (bits.size % 8 != 0) bits += false
        var pad = 0xec
        while (bits.size < DATA[v] * 8) { put(pad, 8); pad = pad xor (0xec xor 0x11) }
        val data = IntArray(DATA[v]) { i -> (0..7).fold(0) { a, b -> a shl 1 or if (bits[i * 8 + b]) 1 else 0 } }
        // Split into blocks, the short ones first, and then dealt out like cards, so that one stain does not hit a whole block.
        val n = BLOCKS[v]
        val parts = ArrayList<IntArray>()
        var from = 0
        for (i in 0 until n) { val size = data.size / n + if (i >= n - data.size % n) 1 else 0; parts += data.copyOfRange(from, from + size); from += size }
        fun deal(p: List<IntArray>) = (0 until p.maxOf { it.size }).flatMap { i -> p.mapNotNull { it.getOrNull(i) } }
        val all = (deal(parts) + deal(parts.map { check(it, CHECK[v]) })).toIntArray()
        return (0..7).map { draw(v + 1, all, it) }
    }

    private fun multiply(a: Int, b: Int): Int { var r = 0; for (i in 7 downTo 0) { r = r shl 1 xor (r shr 7) * 0x11d; r = r xor (b shr i and 1) * a }; return r }

    private fun check(data: IntArray, n: Int): IntArray {
        val g = IntArray(n).also { it[n - 1] = 1 }
        var root = 1
        repeat(n) { for (j in 0 until n) { g[j] = multiply(g[j], root); if (j + 1 < n) g[j] = g[j] xor g[j + 1] }; root = multiply(root, 2) }
        val r = IntArray(n)
        for (b in data) { val f = b xor r[0]; for (i in 0 until n - 1) r[i] = r[i + 1]; r[n - 1] = 0; for (i in 0 until n) r[i] = r[i] xor multiply(g[i], f) }
        return r
    }

    private fun draw(version: Int, words: IntArray, mask: Int): Array<BooleanArray> {
        val n = 17 + 4 * version
        val m = Array(n) { BooleanArray(n) }; val fixed = Array(n) { BooleanArray(n) }
        fun set(x: Int, y: Int, dark: Boolean) { if (x in 0 until n && y in 0 until n) { m[y][x] = dark; fixed[y][x] = true } }
        for (i in 0 until n) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        for ((cx, cy) in listOf(3 to 3, n - 4 to 3, 3 to n - 4)) for (dy in -4..4) for (dx in -4..4) { val d = maxOf(abs(dx), abs(dy)); set(cx + dx, cy + dy, d != 2 && d != 4) }
        val marks = marks(version)
        for (cx in marks) for (cy in marks) {
            // Not on top of the three big corners.
            if (cx == 6 && cy == 6 || cx == 6 && cy == n - 7 || cx == n - 7 && cy == 6) continue
            for (dy in -2..2) for (dx in -2..2) set(cx + dx, cy + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
        if (version > 6) {
            var r = version
            repeat(12) { r = r shl 1 xor (r shr 11) * 0x1f25 }
            val w = version shl 12 or r
            for (k in 0..17) { val dark = w shr k and 1 == 1; set(n - 11 + k % 3, k / 3, dark); set(k / 3, n - 11 + k % 3, dark) }
        }
        // Which mask and error level, twice.
        val info = 1 shl 3 or mask
        var rest = info
        repeat(10) { rest = rest shl 1 xor (rest shr 9) * 0x537 }
        val f = (info shl 10 or rest) xor 0x5412
        fun bit(i: Int) = f shr i and 1 == 1
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(n - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, n - 15 + i, bit(i))
        set(8, n - 8, true)
        var i = 0
        var right = n - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until n) for (j in 0..1) {
                val x = right - j
                val y = if ((right + 1) and 2 == 0) n - 1 - step else step
                if (fixed[y][x]) continue
                val dark = i < words.size * 8 && words[i shr 3] shr (7 - (i and 7)) and 1 == 1
                i++
                val flip = when (mask) {
                    0 -> (x + y) % 2 == 0; 1 -> y % 2 == 0; 2 -> x % 3 == 0; 3 -> (x + y) % 3 == 0; 4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0; 6 -> (x * y % 2 + x * y % 3) % 2 == 0; else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                m[y][x] = dark != flip
            }
            right -= 2
        }
        return m
    }

    /** How hard a pattern is to read: long runs, blocks, and too much of one colour. */
    private fun penalty(m: Array<BooleanArray>): Int {
        val n = m.size
        var p = 0
        for (turn in 0..1) for (a in 0 until n) {
            var run = 0
            for (b in 0 until n) {
                fun at(k: Int) = if (turn == 0) m[a][k] else m[k][a]
                run = if (b > 0 && at(b) == at(b - 1)) run + 1 else 1
                if (run == 5) p += 3 else if (run > 5) p++
            }
        }
        for (y in 0 until n - 1) for (x in 0 until n - 1) if (m[y][x] == m[y][x + 1] && m[y][x] == m[y + 1][x] && m[y][x] == m[y + 1][x + 1]) p += 3
        val dark = m.sumOf { r -> r.count { it } }
        return p + abs(dark * 20 - n * n * 10) / (n * n) * 10
    }
}
