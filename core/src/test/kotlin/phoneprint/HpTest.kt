package phoneprint

import org.junit.Assert.assertEquals
import org.junit.Test
import phoneprint.driver.HpHostLaser
import phoneprint.driver.HpXqx
import phoneprint.driver.HpZjs
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.raster.Page
import phoneprint.raster.Paper
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * The numbers were made with foo2zjs and foo2xqx, given the same two pages of dots, with the time of the job set to a
 * fixed one. Our output must be the same, byte for byte, which also proves the JBIG packing.
 */
class HpTest {
    /** White, checks, noise, a regular dot pattern (which makes the packer move its template), black and rings. */
    private class Pattern(w: Int, h: Int) : Page(w, h, 600, 600, 1) {
        private var y = 0
        private var seed = 1L
        override fun read(row: ByteArray) {
            for (x in 0 until width) row[x] = if (when (y / 40 % 6) {
                0 -> false
                1 -> (x / 24 + y / 24) and 1 == 1
                2 -> { seed = seed * 1103515245 + 12345 and 0x7fffffff; seed shr 16 and 1 == 1L }
                3 -> y * 37 % 127 shr (x % 7) and 1 == 1
                4 -> true
                else -> (x * x + y * y) / 5000 and 1 == 1
            }) 0 else -1
            y++
        }
    }

    private fun check(driver: HpHostLaser, language: Language, paper: Paper, model: String, expected: String) = synchronized(driver) {
        val setup = PrintSetup(language, paper, 600, false, false, model = model)
        val m = driver.media(setup)
        val digest = MessageDigest.getInstance("SHA-256")
        val out = DigestOutputStream(object : OutputStream() { override fun write(b: Int) {}; override fun write(b: ByteArray, o: Int, l: Int) {} }, digest)
        val clock = driver.clock
        driver.clock = { "20260101000000" }
        try {
            driver.begin(out, setup)
            for (n in 1..2) driver.page(out, setup, m, Pattern(m.width, m.height), n, 0)
            driver.end(out, setup)
        } finally { driver.clock = clock }
        assertEquals(expected, digest.digest().joinToString("") { "%02x".format(it) })
    }

    @Test fun `LaserJet 1020, A4`() = check(HpZjs, Language.HPZJS, Paper.A4, "HP LaserJet 1020", "9bc8e6cef47580eeaddb6834a1eb79a7632d3f71ba0b13bf5de092892ebcdacb")
    @Test fun `LaserJet P1102, Letter`() = check(HpZjs, Language.HPZJS, Paper.LETTER, "HP LaserJet Professional P1102", "0f1d30adee2a70ebc1e22bb7ceac946121719eacf97eb7aab0eb1d52f391f73a")
    @Test fun `LaserJet P1005, A4`() = check(HpXqx, Language.HPXQX, Paper.A4, "HP LaserJet P1005", "e31ebd2fea8dda544ae6fea54bf3c3b56af02eaae19edab87043c2888a5c4fa6")
    @Test fun `LaserJet P1005, A5`() = check(HpXqx, Language.HPXQX, Paper.A5, "HP LaserJet P1005", "f6d311d284ae7efd40f222bd4abd4a8498bf4dbe81c4c38114f8214f2b190573")
}
