package phoneprint.sim

import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import phoneprint.job.Format
import phoneprint.job.RenderTarget
import phoneprint.job.Renderer
import phoneprint.raster.DocumentException
import phoneprint.raster.Page
import phoneprint.raster.PageSource
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.min

/** Draws PDFs and photos on a computer. The phone uses Android's own drawing instead. */
class PcRenderer : Renderer {
    override fun open(file: File, format: Format, target: RenderTarget): PageSource = if (format == Format.PDF) Pdf(file, target) else Photo(file, target)

    private class ImagePage(private val img: BufferedImage, dpi: Int, colour: Boolean) : Page(img.width, img.height, dpi, dpi, if (colour) 3 else 1) {
        private var y = 0
        private val rgb = IntArray(width)
        override fun read(row: ByteArray) {
            img.getRGB(0, y++, width, 1, rgb, 0, width)
            if (channels == 3) for (x in 0 until width) { val p = rgb[x]; row[x * 3] = (p shr 16).toByte(); row[x * 3 + 1] = (p shr 8).toByte(); row[x * 3 + 2] = p.toByte() }
            else for (x in 0 until width) { val p = rgb[x]; row[x] = (((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) shr 8).toByte() }
        }
    }

    private class Pdf(file: File, private val target: RenderTarget) : PageSource {
        private val doc = try { Loader.loadPDF(file) } catch (e: Exception) { throw DocumentException("The PDF is damaged or locked") }
        private var next = 0
        override val count get() = (1..doc.numberOfPages).count(target::wants)
        override fun next(): Page? {
            while (next < doc.numberOfPages && !target.wants(next + 1)) next++
            if (next >= doc.numberOfPages) return null
            val box = doc.getPage(next).cropBox
            val turned = doc.getPage(next).rotation % 180 != 0
            var w = (if (turned) box.height else box.width).toDouble(); var h = (if (turned) box.width else box.height).toDouble()
            val m = target.media
            val pw = m.paper.width * 72 / 2540.0; val ph = m.paper.height * 72 / 2540.0
            if (w > h != pw > ph) { doc.getPage(next).rotation = (doc.getPage(next).rotation + 90) % 360; val t = w; w = h; h = t }
            val scale = min(1.0, min(pw / w, ph / h)).let { if (it > 0.99) 1.0 else it }
            val img = PDFRenderer(doc).renderImage(next++, (scale * m.dpi / 72).toFloat(), ImageType.RGB)
            return ImagePage(img, m.dpi, target.colour)
        }
        override fun close() = doc.close()
    }

    private class Photo(file: File, private val target: RenderTarget) : PageSource {
        private var img: BufferedImage? = try { ImageIO.read(file) } catch (e: Exception) { null } ?: throw DocumentException("The picture is damaged")
        override fun next(): Page? {
            var src = img ?: return null
            img = null
            val m = target.media
            if (src.width > src.height != m.width > m.height) {
                val r = BufferedImage(src.height, src.width, BufferedImage.TYPE_INT_RGB)
                r.createGraphics().apply { translate(src.height, 0); rotate(Math.PI / 2); drawImage(src, 0, 0, null); dispose() }
                src = r
            }
            val page = BufferedImage(m.fullWidth, m.fullHeight, BufferedImage.TYPE_INT_RGB)
            val sx = m.width.toDouble() / src.width; val sy = m.height.toDouble() / src.height
            val s = if (target.fill) maxOf(sx, sy) else minOf(sx, sy)
            val w = (src.width * s).toInt(); val h = (src.height * s).toInt()
            page.createGraphics().apply {
                color = Color.WHITE; fillRect(0, 0, page.width, page.height)
                setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                setClip(m.x, m.y, m.width, m.height)
                drawImage(src, m.x + (m.width - w) / 2, m.y + (m.height - h) / 2, w, h, null); dispose()
            }
            return ImagePage(page, m.dpi, target.colour)
        }
        override val count get() = 1
        override fun close() {}
    }
}
