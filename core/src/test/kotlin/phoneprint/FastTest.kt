package phoneprint

import phoneprint.device.PrinterGoneException
import phoneprint.driver.HpXqx
import phoneprint.driver.HpZjs
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.job.Ahead
import phoneprint.raster.FittedPage
import phoneprint.raster.Page
import phoneprint.raster.Paper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The shortcuts that make printing faster must not change what is printed. */
class FastTest {
    /** Bands of white, text-like lines, lone dots and shades. [tells]: says which lines are white, as the readers do. */
    private class Mixed(w: Int, h: Int, dpi: Int, channels: Int, val tells: Boolean) : Page(w, h, dpi, dpi, channels) {
        private var y = 0
        override fun read(row: ByteArray) {
            val r = Random(y.toLong()); row.fill(-1)
            when (y / 23 % 5) {
                1 -> for (i in row.indices) if (i / 40 % 3 == 0 && r.nextInt(3) > 0) row[i] = 0
                2 -> row[r.nextInt(row.size)] = 100
                3 -> for (i in row.indices) row[i] = (i * 255 / row.size + r.nextInt(20)).coerceAtMost(255).toByte()
            }
            y++
            white = tells && row.all { it == (-1).toByte() }
        }
    }

    @Test fun knowingWhichLinesAreWhiteChangesNothing() {
        HpZjs.clock = { "20260101000000" }; HpXqx.clock = HpZjs.clock
        for (l in Language.values()) for (colour in setOf(false, l.colour)) for (channels in listOf(1, 3)) for (dpi in listOf(l.dpis.first(), 150, 400)) {
            val setup = PrintSetup(l, if (l == Language.ESCPOS) Paper.ROLL_58 else Paper.A5, l.dpis.first(), colour, false)
            val media = l.driver.media(setup)
            fun print(tells: Boolean) = ByteArrayOutputStream().also { out ->
                val page = Mixed(setup.paper.width * dpi / 2540, setup.paper.height * dpi / 2540, dpi, channels, tells)
                l.driver.page(out, setup, media, FittedPage(page, media, colour), 1, 0)
            }.toByteArray()
            assertArrayEquals("$l colour=$colour channels=$channels dpi=$dpi", print(false), print(true))
        }
    }

    @Test fun aheadKeepsTheOrder() {
        val got = ByteArrayOutputStream(); val r = Random(1)
        val all = ByteArray(3_000_000).also(r::nextBytes)
        Ahead(3, "test") { b, n -> if (r.nextInt(8) == 0) Thread.sleep(2); got.write(b, 0, n) }.use { a ->
            var at = 0
            val sizes = Random(2)
            while (at < all.size) { val n = minOf(sizes.nextInt(90_000), all.size - at); if (n == 1) a.write(all[at].toInt()) else a.write(all, at, n); at += n; if (sizes.nextInt(20) == 0) a.flush() }
            a.flush()
            assertArrayEquals(all, got.toByteArray())
        }
    }

    @Test(timeout = 10_000) fun aFailureReachesTheWriterAsItIs() {
        val a = Ahead(2, "test") { _, _ -> throw PrinterGoneException() }
        val seen = try { repeat(100) { a.write(ByteArray(50_000)) }; "nothing" } catch (e: PrinterGoneException) { "gone" }
        assertEquals("gone", seen)
        assertEquals("gone", try { a.flush(); "nothing" } catch (e: PrinterGoneException) { "gone" })
        a.close()
    }

    /** After close nobody writes to the cable any more: the next thing on it may be a reset. */
    @Test(timeout = 10_000) fun closeDropsTheRestAndWaitsForWhatIsOnItsWay() {
        val began = CountDownLatch(1); var pieces = 0; var busy = false
        val a = Ahead(4, "test") { _, _ -> busy = true; began.countDown(); Thread.sleep(200); pieces++; busy = false }
        a.write(ByteArray(200_000))
        assertTrue(began.await(5, TimeUnit.SECONDS))
        a.close()
        assertEquals(1, pieces); assertEquals(false, busy)
    }
}
