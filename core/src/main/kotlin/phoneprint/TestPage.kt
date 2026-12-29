package phoneprint

import phoneprint.raster.Paper
import java.io.ByteArrayOutputStream
import java.util.Locale

/** A one-page PDF that shows whether the printer is set up right: edges, sharpness, shades and colours. */
object TestPage {
    fun pdf(printer: String, language: String, paper: Paper, dpi: Int, colour: Boolean): ByteArray {
        val w = paper.width * 72 / 2540.0
        val h = paper.height * 72 / 2540.0
        val roll = paper in Paper.ROLLS
        val s = StringBuilder()
        fun n(v: Double) = String.format(Locale.ROOT, "%.2f", v)
        fun text(x: Double, y: Double, size: Int, t: String) { s.append("BT /F1 $size Tf ${n(x)} ${n(y)} Td (${t.filter { it.code in 32..126 }.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")}) Tj ET\n") }
        val left = if (roll) 14.0 else 54.0
        val wide = w - 2 * left
        var y = if (roll) h - 40 else h - 100
        val big = if (roll) 16 else 34
        val small = if (roll) 8 else 12

        if (!roll) {
            // A frame 8 mm from the edge of the paper. All four sides should be on the page, at the same distance.
            s.append("0.75 w 22.68 22.68 ${n(w - 45.35)} ${n(h - 45.35)} re S\n")
        }
        // A leaf, as a smooth curved shape.
        val lx = w - left - (if (roll) 30 else 90); val k = if (roll) 0.33 else 1.0
        s.append("q 1 0 0 1 ${n(lx)} ${n(y - 40 * k)} cm ${n(k)} 0 0 ${n(k)} 0 0 cm ${if (colour) "0.29 0.45 0.27" else "0.35 0.35 0.35"} rg 0 0 m -10 50 30 90 88 92 c 90 34 54 -6 0 0 c f 1 1 1 RG 2 w 4 4 m 30 30 55 60 80 84 c S Q\n")
        text(left, y, big, "It works!")
        y -= big * 1.1
        listOf(printer, "Language: $language", "$dpi dots per inch, ${paper.label} paper").filter { it.isNotBlank() }.forEach { y -= small * 1.5; text(left, y, small, it) }

        y -= small * 3.0
        text(left, y, small, if (roll) "Shades" else "Shades: ten even steps from white to black")
        val step = wide / 10
        val bar = if (roll) 18.0 else 44.0
        y -= bar + 8
        for (i in 0..9) s.append("${n(1 - i / 9.0)} g ${n(left + i * step)} ${n(y)} ${n(step)} ${n(bar)} re f\n")
        s.append("0 g 0.5 w ${n(left)} ${n(y)} ${n(wide)} ${n(bar)} re S\n")

        if (colour) {
            y -= small * 2.5
            text(left, y, small, "Colours: red, green, blue, cyan, magenta, yellow")
            y -= bar + 8
            listOf("1 0 0", "0 1 0", "0 0 1", "0 1 1", "1 0 1", "1 1 0").forEachIndexed { i, c -> s.append("$c rg ${n(left + i * wide / 6)} ${n(y)} ${n(wide / 6)} ${n(bar)} re f\n") }
            s.append("0 g\n")
        }

        y -= small * 2.5
        text(left, y, small, if (roll) "Lines" else "Lines: none should be missing")
        y -= bar + 8
        var x = left
        for (width in listOf(0.24, 0.5, 1.0, 2.0)) repeat(if (roll) 6 else 12) { s.append("${n(width)} w ${n(x)} ${n(y)} m ${n(x)} ${n(y + bar)} l S\n"); x += width * 2 + (if (roll) 1.5 else 2.0) }

        y -= small * 2.0
        for (size in if (roll) listOf(5, 7) else listOf(5, 7, 9, 12)) { y -= size * 1.6; text(left, y, size, "Small print, size $size. The quick brown fox jumps over the lazy dog.".let { if (roll) it.take(40) else it }) }

        val content = s.toString().toByteArray(Charsets.ISO_8859_1)
        val out = ByteArrayOutputStream()
        val offsets = ArrayList<Int>()
        fun put(t: String) = out.write(t.toByteArray(Charsets.ISO_8859_1))
        fun obj(body: () -> Unit) { offsets += out.size(); put("${offsets.size} 0 obj\n"); body(); put("\nendobj\n") }
        put("%PDF-1.4\n")
        obj { put("<</Type/Catalog/Pages 2 0 R>>") }
        obj { put("<</Type/Pages/Kids[3 0 R]/Count 1>>") }
        obj { put("<</Type/Page/Parent 2 0 R/MediaBox[0 0 ${n(w)} ${n(h)}]/Contents 4 0 R/Resources<</Font<</F1 5 0 R>>>>>>") }
        obj { put("<</Length ${content.size}>>stream\n"); out.write(content); put("\nendstream") }
        obj { put("<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>") }
        val xref = out.size()
        put("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { put(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        put("trailer<</Size ${offsets.size + 1}/Root 1 0 R>>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }
}
