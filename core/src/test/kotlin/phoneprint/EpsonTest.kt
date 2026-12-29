package phoneprint

import phoneprint.driver.EpsonInkjet
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The numbers were made with Epson's own Linux driver (epson-inkjet-printer-escpr 1.8.10, the "epson-escpr" program),
 * given the same two pages. Our output must be the same, byte for byte.
 */
class EpsonTest {
    /** White, stripes, noise that cannot be packed, short repeats and long repeats, line by line. */
    private class Pattern(w: Int, h: Int, colours: Int) : Page(w, h, 360, 360, colours) {
        private var y = 0
        private var seed = 1L
        override fun read(row: ByteArray) {
            val n = channels
            for (x in 0 until width) for (c in 0 until n) row[x * n + c] = when (y % 5) {
                0 -> 255
                1 -> x * 3 + y + c
                2 -> { seed = seed * 1103515245 + 12345 and 0x7fffffff; (seed shr 16).toInt() }
                3 -> x / (1 + y % 7) * 5 + c * 9
                else -> x / 130 * 31 + c
            }.toByte()
            y++
        }
    }

    private fun check(paper: Paper, colour: Boolean, fine: Boolean, expected: String) {
        val setup = PrintSetup(Language.ESCPR, paper, 360, colour, false, fine = fine)
        val m = EpsonInkjet.media(setup)
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DigestOutputStream(object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, o: Int, l: Int) {} }, digest)
        EpsonInkjet.begin(out, setup)
        // The reference was given the same two pages, so the noise starts again on the second.
        for (n in 1..2) EpsonInkjet.page(out, setup, m, Pattern(m.width, m.height, if (colour) 3 else 1), n, 2 - n)
        EpsonInkjet.end(out, setup)
        assertEquals("${paper.label} colour=$colour", expected, digest.digest().joinToString("") { "%02x".format(it) })
    }

    @Test fun `same bytes as Epson's own driver, A4 in colour`() = check(Paper.A4, true, false, "01a5c6b444c48dac09a8217d253674e44af60896468cb0cc1556506da4b38916")
    @Test fun `same bytes as Epson's own driver, A4 in grey, fine`() = check(Paper.A4, false, true, "cfeb319c2eac906a2a5b36cf91aa23dc8365fb669f561e6f5a91c0a62f65d449")
    @Test fun `same bytes as Epson's own driver, Letter`() = check(Paper.LETTER, true, false, "734ee34a7f75df37aa8dd5ce5abd14186bba7483a7942da1dc965c7e4b79e1c5")
    @Test fun `same bytes as Epson's own driver, Legal`() = check(Paper.LEGAL, true, false, "01c1941ad8737c5a6c5d107e14c14823cbcf41e7df188bfa89a56718557da7fc")
    @Test fun `same bytes as Epson's own driver, A5`() = check(Paper.A5, true, false, "db8c521722ed8e041e98dac281b38ea7fedb8d2f334a25af96e5e0e286e61c2e")
}
