package phoneprint.job

import phoneprint.raster.DocumentException
import phoneprint.raster.Media
import phoneprint.raster.PageSource
import phoneprint.raster.PwgReader
import phoneprint.raster.UrfReader
import java.io.File
import java.io.InputStream

enum class Format(val mime: String) {
    PWG("image/pwg-raster"), URF("image/urf"), PDF("application/pdf"), JPEG("image/jpeg"), PNG("image/png"),
    /** Not announced to clients, but people do send them from the web page and from the phone. */
    WEBP("image/webp"), HEIC("image/heic");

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

internal fun openDocument(file: File, format: Format, target: RenderTarget, renderer: Renderer): PageSource = when (format) {
    Format.PWG -> PwgReader(file.inputStream())
    Format.URF -> UrfReader(file.inputStream())
    else -> renderer.open(file, format, target)
}

/** Copies with a limit, so that a client cannot fill the phone. */
internal fun copyLimited(input: InputStream, file: File, limit: Long, fits: () -> Boolean = { true }): Long {
    var total = 0L
    var checked = 0L
    file.outputStream().use { out ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw TooLargeException()
            if (total - checked > 1 shl 20) { checked = total; if (!fits()) throw DocumentException("Too many large documents are waiting") }
            if (file.parentFile!!.usableSpace < 30L * 1024 * 1024) throw DocumentException("The phone is out of storage space")
            out.write(buffer, 0, n)
        }
    }
    return total
}

class TooLargeException : java.io.IOException("The document is too large")
