package phoneprint.device

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

/**
 * Some small HP lasers have no software of their own: after every power-on they wait for a file from the computer.
 * HP owns that file, so it cannot come with this app. The person gets it from HP once, and this finds the right part.
 *
 * The packing for old kinds of files follows arm2hpdl from foo2zjs by Rick Richardson (GPL-2.0-or-later).
 */
object StartupFile {
    /** HP's own page for people who print from Linux. The files there ending in ".run" contain everything needed. */
    const val SOURCE = "https://www.openprinting.org/download/printdriver/auxfiles/HP/plugins/"

    private val forgetful = Regex("LaserJet (1018|1020|P1005|P1006|P1007|P1008|P1505)\\b", RegexOption.IGNORE_CASE)
    private val fileName = Regex("(?:sihp|hp_laserjet_(?:professional_)?)(p?\\d{4})(?![\\dn])", RegexOption.IGNORE_CASE)
    private val sameAs = mapOf("P1007" to "P1005", "P1008" to "P1006")

    private const val LARGEST = 4 shl 20
    private const val LARGEST_PACKAGE = 200L shl 20

    /** The model, such as "P1005", when the printer is waiting for its file. Once it has it, it reports a version. */
    fun neededBy(id: DeviceId): String? =
        if (id.raw.contains("FWVER:", ignoreCase = true)) null else forgetful.find(id.model)?.groupValues?.get(1)?.uppercase()

    /**
     * Finds the file for [model] in what the person chose: HP's package, an archive, or the file itself.
     * Returns what to send to the printer, or explains in an [IOException] what is wrong.
     */
    fun find(chosen: InputStream, name: String, model: String): ByteArray {
        val input = PushbackInputStream(Limited(chosen).buffered(), 1024)
        val start = input.peek(2)
        if (start.startsWith("#!")) {
            // HP's package is a small script with an archive behind it.
            var before = 0; var last = 0
            while (true) {
                val b = input.read()
                if (b < 0 || ++before > 200_000) throw IOException("This is not HP's printer package")
                if (last == '\n'.code && b == 0x1f) {
                    input.unread(b)
                    if (input.peek(3).let { it.size == 3 && it[1] == 0x8b.toByte() && it[2] == 8.toByte() }) break
                    input.read()
                }
                last = b
            }
            return archive(GZIPInputStream(input), model)
        }
        val inside = if (start.isGzip()) PushbackInputStream(Limited(GZIPInputStream(input)).buffered(), 1024) else input
        if (inside.peek(262).let { it.size == 262 && String(it, 257, 5, Charsets.ISO_8859_1) == "ustar" }) return archive(inside, model)
        if (!fits(name, model)) throw IOException("\"${name.take(60)}\" is not the file for the $model")
        return ready(inside.upTo(LARGEST))
    }

    private fun fits(name: String, model: String): Boolean {
        val m = fileName.find(name.substringAfterLast('/'))?.groupValues?.get(1)?.uppercase() ?: return false
        return m == model || m == sameAs[model]
    }

    private fun archive(packed: InputStream, model: String): ByteArray {
        val input = Limited(packed)
        val head = ByteArray(512)
        while (input.fill(head) && head[0] != 0.toByte()) {
            fun text(at: Int, n: Int) = String(head, at, n, Charsets.ISO_8859_1).substringBefore('\u0000').trim()
            val size = text(124, 12).toLongOrNull(8) ?: throw IOException("The package is damaged")
            val padded = (size + 511) / 512 * 512
            val plain = head[156] == '0'.code.toByte() || head[156] == 0.toByte()
            if (plain && size in 1..LARGEST && fits(text(0, 100), model)) {
                val b = ByteArray(size.toInt())
                if (!input.fill(b)) throw IOException("The package is not complete. Download it again")
                return ready(if (b.isGzip()) GZIPInputStream(b.inputStream()).upTo(LARGEST) else b)
            }
            var left = padded
            while (left > 0) { val n = input.skip(left); if (n > 0) left -= n else if (input.read() >= 0) left-- else throw IOException("The package is not complete. Download it again") }
        }
        throw IOException("There is nothing for the $model in this package")
    }

    /** Checks that it is one of the kinds HP uses, and wraps it if it is only the bare program. */
    private fun ready(b: ByteArray): ByteArray = when {
        b.startsWith("\u001b%-12345X@PJL ENTER LANGUAGE=ACL") || b.startsWith("\u00be\u00efAB") -> b
        b.startsWith("\u007fELF") -> {
            val section = byteArrayOf(0xc0.toByte(), 0xde.toByte()) + "ABCDEFGH".toByteArray() + byteArrayOf(0, 0)
            if (b.size % 2 != 0) throw IOException("The file is damaged")
            val out = ByteArrayOutputStream(b.size + 40)
            out.write(byteArrayOf(0xbe.toByte(), 0xef.toByte())); out.write("ABCDEFGH".toByteArray())
            out.number(b.size + 16); out.write(ByteArray(3)); out.write(section); out.write(b)
            var sum = 0L
            for (part in listOf(section, b)) for (i in part.indices step 2) sum += (part[i].toInt() and 255) or (part[i + 1].toInt() and 255 shl 8)
            while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
            sum = sum.inv()
            out.write(0xff); out.write(0xff); out.write(sum.toInt() and 255); out.write(sum.toInt() shr 8 and 255)
            out.toByteArray()
        }
        b.startsWith("20") -> ByteArrayOutputStream(b.size + 60).apply {
            write("\u001b%-12345X@PJL ENTER LANGUAGE=ACL\r\n".toByteArray())
            write(byteArrayOf(0, 0xac.toByte(), 0xc0.toByte(), 0xde.toByte())); number(b.size - 8)
            write(b); write("\u001b%-12345X".toByteArray())
        }.toByteArray()
        else -> throw IOException("This is not a start-up file for an HP printer")
    }

    private fun ByteArrayOutputStream.number(v: Int) { for (s in listOf(24, 16, 8, 0)) write(v ushr s) }
    private fun ByteArray.startsWith(s: String) = size >= s.length && s.indices.all { this[it] == s[it].code.toByte() }
    private fun ByteArray.isGzip() = size >= 2 && this[0] == 0x1f.toByte() && this[1] == 0x8b.toByte()

    private fun InputStream.fill(b: ByteArray): Boolean { var at = 0; while (at < b.size) { val n = read(b, at, b.size - at); if (n < 0) return false; at += n }; return true }
    private fun PushbackInputStream.peek(n: Int): ByteArray {
        val b = ByteArray(n); var at = 0
        while (at < n) { val r = read(b, at, n - at); if (r < 0) break; at += r }
        unread(b, 0, at)
        return b.copyOf(at)
    }
    private fun InputStream.upTo(most: Int): ByteArray {
        val out = ByteArrayOutputStream(); val b = ByteArray(16384)
        while (true) { val n = read(b); if (n < 0) return out.toByteArray(); if (out.size() + n > most) throw IOException("The file is too large"); out.write(b, 0, n) }
    }

    /** A small packed file can unpack to an endless one. */
    private class Limited(private val from: InputStream) : InputStream() {
        private var left = LARGEST_PACKAGE
        private fun took(n: Int): Int { if (n > 0) { left -= n; if (left < 0) throw IOException("The file is too large") }; return n }
        override fun read(): Int = from.read().also { if (it >= 0) took(1) }
        override fun read(b: ByteArray, o: Int, l: Int): Int = try { took(from.read(b, o, l)) } catch (e: EOFException) { throw IOException("The package is not complete. Download it again") }
        override fun close() = from.close()
    }
}
