package phoneprint.job

import phoneprint.raster.DocumentException
import phoneprint.raster.Media
import phoneprint.raster.PageSource
import phoneprint.raster.PwgReader
import phoneprint.raster.RasterReader
import phoneprint.raster.UrfReader
import java.io.File
import java.io.IOException
import java.io.InputStream

enum class Format(val mime: String) {
    PWG("image/pwg-raster"), URF("image/urf"), PDF("application/pdf"), JPEG("image/jpeg"), PNG("image/png"),
    /** Not announced to clients, but people do send them from the web page and from the phone. */
    WEBP("image/webp"), HEIC("image/heic");

    val pageByPage get() = this == PWG || this == URF

    companion object {
        fun of(mime: String) = values().firstOrNull { it.mime.equals(mime, ignoreCase = true) }

        /** Looks at the first bytes. What a client says about its own document is not relied on. */
        fun sniff(head: ByteArray, length: Int): Format? {
            fun starts(s: String) = length >= s.length && s.indices.all { head[it] == s[it].code.toByte() }
            return when {
                starts("RaS2") -> PWG
                starts("UNIRAST") -> URF
                length >= 3 && head[0] == 0xff.toByte() && head[1] == 0xd8.toByte() && head[2] == 0xff.toByte() -> JPEG
                length >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() && head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte() -> PNG
                starts("RIFF") && length >= 12 && String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> WEBP
                length >= 12 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" && String(head, 8, 4, Charsets.ISO_8859_1) in setOf("heic", "heix", "mif1", "msf1", "heim", "heis") -> HEIC
                // Some programs put a few bytes, or a printer command, before the PDF.
                String(head, 0, minOf(length, 1024), Charsets.ISO_8859_1).contains("%PDF-") -> PDF
                else -> null
            }
        }
    }
}

/** What a PDF or a photo should be drawn onto: a page the size of the paper, at the printer's resolution. */
class RenderTarget(val media: Media, val colour: Boolean, val fill: Boolean, val pages: List<IntRange>) {
    fun wants(page: Int) = pages.isEmpty() || pages.any { page in it }
}

/** Draws PDFs and photos. The phone and the test computer have different tools for this. */
interface Renderer {
    /** Pages must come out at the full paper size of [target], ready for the fitting step. */
    fun open(file: File, format: Format, target: RenderTarget): PageSource
}

/** The formats that come page after page. The others can only be opened when all of the file is there. */
internal fun pageByPage(input: InputStream, format: Format): RasterReader? = when (format) {
    Format.PWG -> PwgReader(input)
    Format.URF -> UrfReader(input)
    else -> null
}

internal fun openDocument(file: File, format: Format, target: RenderTarget, renderer: Renderer): PageSource =
    if (format.pageByPage) file.inputStream().let { input -> try { pageByPage(input, format)!! } catch (e: IOException) { input.close(); throw e } }
    else renderer.open(file, format, target)

/**
 * A document on its way in. Everything that is read from it is in [file] by then, so whoever reads this can tell others
 * how far the file is complete. With a limit, so that a client cannot fill the phone.
 */
internal class Arriving(private val input: InputStream, private val file: File, private val limit: Long, private val wanted: () -> Boolean, private val fits: () -> Boolean) : InputStream() {
    private val out = file.outputStream()
    private var checked = 0L
    private var head = ByteArray(0)
    private var headAt = 0
    private val one = ByteArray(1)
    var total = 0L; private set
    /** Why it stopped arriving. Someone who only looks at the pages may take this for a damaged document. */
    var failure: IOException? = null; private set

    private fun take(b: ByteArray, off: Int, len: Int): Int {
        failure?.let { throw it }
        try {
            val n = input.read(b, off, len)
            if (n < 0) return n
            total += n
            if (total > limit) throw TooLargeException()
            if (total - checked > 1 shl 20) { checked = total; if (!fits()) throw DocumentException("Too many large documents are waiting") }
            if (file.parentFile!!.usableSpace < 30L * 1024 * 1024) throw DocumentException("The phone is out of storage space")
            // The rest of a job that is over still has to be read, or the sender does not hear about it.
            if (wanted()) out.write(b, off, n)
            return n
        } catch (e: IOException) { failure = e; throw e }
    }

    /** The first bytes, which are then read again. */
    fun peek(size: Int): ByteArray {
        val b = ByteArray(size)
        var n = 0
        while (n < size) { val got = take(b, n, size - n); if (got < 0) break; n += got }
        head = b.copyOf(n)
        return head
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (headAt == head.size) return take(b, off, len)
        val n = minOf(len, head.size - headAt)
        System.arraycopy(head, headAt, b, off, n)
        headAt += n
        return n
    }
    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255

    fun takeRest() { val b = ByteArray(64 * 1024); while (read(b, 0, b.size) >= 0) { } }
    override fun close() = out.close()
}

class TooLargeException : IOException("The document is too large")
