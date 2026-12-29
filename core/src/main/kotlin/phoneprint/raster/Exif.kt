package phoneprint.raster

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** Phones save photos lying on their side, with a note saying how to turn them. This reads the note. */
object Exif {
    /** 1 to 8, as in the EXIF standard; 1 means upright, and is also the answer when there is no note. */
    fun orientation(jpeg: InputStream): Int = try { find(DataInputStream(jpeg.buffered())) } catch (e: EOFException) { 1 } catch (e: IOException) { 1 }

    private fun find(d: DataInputStream): Int {
        if (d.readUnsignedShort() != 0xffd8) return 1
        while (true) {
            var marker = d.readUnsignedShort()
            while (marker == 0xffff) marker = 0xff00 or d.readUnsignedByte()
            if (marker shr 8 != 0xff || marker == 0xffda || marker == 0xffd9) return 1
            val size = d.readUnsignedShort() - 2
            if (size < 0) return 1
            val block = ByteArray(size)
            d.readFully(block)
            if (marker == 0xffe1 && size > 14 && String(block, 0, 4, Charsets.ISO_8859_1) == "Exif") return read(block)
        }
    }

    private fun read(b: ByteArray): Int {
        val little = b[6] == 'I'.code.toByte()
        fun u8(i: Int) = if (i in b.indices) b[i].toInt() and 255 else 0
        fun u16(i: Int) = if (little) u8(i) or (u8(i + 1) shl 8) else u8(i) shl 8 or u8(i + 1)
        val at = 6 + if (little) u16(10) or (u16(12) shl 16) else u16(10) shl 16 or u16(12)
        if (at < 0 || at > b.size) return 1
        for (i in 0 until minOf(u16(at), 100)) if (u16(at + 2 + i * 12) == 0x112) return u16(at + 2 + i * 12 + 8).let { if (it in 1..8) it else 1 }
        return 1
    }
}
