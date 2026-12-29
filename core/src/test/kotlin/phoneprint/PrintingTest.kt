package phoneprint

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.driver.Pcl5
import phoneprint.ipp.Attr
import phoneprint.ipp.IntRangeValue
import phoneprint.ipp.Op
import phoneprint.ipp.Status
import phoneprint.ipp.Tag
import phoneprint.job.JobState
import phoneprint.raster.FittedPage
import phoneprint.raster.Page
import phoneprint.raster.Paper
import phoneprint.raster.PwgReader
import phoneprint.raster.UrfReader
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class PrintingTest {
    private val a4w = 2480; private val a4h = 3508
    /** Text-like: a black block, thin lines, and a grey ramp. */
    private val picture = { x: Int, y: Int -> if (y in 300..500 && x in 400..900) 0 else if (y in 600..700 && x % 7 == 0) 0 else if (y in 900..1100) x * 255 / 2480 else 255 }

    @Test fun rasterReadersGiveBackEveryPixel() {
        for (channels in listOf(1, 3)) {
            val pixel = { x: Int, y: Int -> if (channels == 1) (x * 7 + y / 3 * 13) and 255 else ((x * 5) and 255 shl 16) or ((y / 2 * 9) and 255 shl 8) or (x / 20 and 255) }
            for ((name, doc) in listOf("pwg" to PwgReader(Make.pwg(333, 97, 300, channels, 2, pixel).inputStream()), "urf" to UrfReader(Make.urf(333, 97, 300, channels, 2, pixel).inputStream()))) {
                repeat(2) {
                    val p = doc.next()!!
                    assertEquals(name, listOf(333, 97, channels, 300), listOf(p.width, p.height, p.channels, p.dpiX))
                    val row = ByteArray(p.stride)
                    for (y in 0 until p.height) { p.read(row); for (x in 0 until p.width) for (c in 0 until channels) assertEquals("$name $x,$y,$c", (if (channels == 1) pixel(x, y) else pixel(x, y) shr (16 - 8 * c)) and 255, row[x * channels + c].toInt() and 255) }
                }
                assertEquals(null, doc.next())
            }
        }
    }

    @Test fun pagesCanBeLeftHalfRead() {
        val doc = PwgReader(Make.pwg(100, 50, pages = 3) { x, _ -> x }.inputStream())
        doc.next()!!.read(ByteArray(100)); doc.next()!!
        assertEquals(100, doc.next()!!.width); assertEquals(null, doc.next())
    }

    private fun checkPicture(rows: List<BooleanArray>) {
        val m = Pcl5.media(PrintSetup(Language.PCL5, Paper.A4, 300, false, false))
        fun dot(x: Int, y: Int) = rows[y - m.y][x - m.x]
        assertTrue(dot(401, 301) && dot(899, 499)); assertFalse(dot(399, 400) || dot(901, 400) || dot(500, 299) || dot(500, 501))
        assertTrue(dot(700, 650)); assertFalse(dot(701, 650))
        val dark = (900..1100).sumOf { y -> (600..700).count { dot(it, y) } } / (201 * 101.0)
        assertEquals("shades survive as dots", 1 - 650 / 2480.0, dark, 0.03)
    }

    @Test fun jobsInBothRasterFormatsReachTheRightPlaceOnPaper() {
        for (doc in listOf(Make.pwg(a4w, a4h, pixel = picture), Make.urf(a4w, a4h, pixel = picture))) Rig().use { r ->
            assertEquals(Status.OK, r.print(doc).code)
            assertEquals(JobState.DONE, r.finished().state)
            checkPicture(readPcl(r.link!!.bytes).single())
            assertEquals("documents are deleted after printing", 0, r.files())
        }
    }

    @Test fun manyPagesCopiesAndPageRanges() = Rig().use { r ->
        r.print(Make.urf(a4w, a4h, pages = 3) { _, _ -> 200 }, Attr("copies", Tag.INTEGER, 2))
        assertEquals(6, r.finished().pagesDone)
        assertEquals(6, readPcl(r.link!!.bytes).size)
        r.print("%PDF-1.4 5".toByteArray(), Attr("page-ranges", Tag.RANGE, IntRangeValue(2, 3)))
        assertEquals(2, r.finished(2).pagesDone)
    }

    @Test fun letterPageOnA4PaperIsShrunkNotCutOrRefused() = Rig().use { r ->
        // Full-width legal page, longer than A4: a line 1 cm from each edge must still be there.
        r.print(Make.pwg(2550, 4200) { x, y -> if (x in 118..122 || x in 2428..2432 || y in 118..124 || y in 4076..4082) 0 else 255 })
        assertEquals(JobState.DONE, r.finished().state)
        val rows = readPcl(r.link!!.bytes).single()
        val middle = rows[rows.size / 2]
        assertTrue("left and right lines", middle.count { it } in 4..14 && middle.indexOfFirst { it } < 400 && middle.indexOfLast { it } > middle.size - 400)
        val centre = rows.map { it[it.size / 2] }
        assertTrue("top and bottom lines", centre.indexOfFirst { it } in 20..140 && centre.indexOfLast { it } > rows.size - 140)
        assertFalse("still asks for A4", String(r.link.bytes, Charsets.ISO_8859_1).contains("&l3A"))
    }

    @Test fun fittingKeepsSizeWhenItFitsAndScalesEvenly() {
        class Flat(w: Int, h: Int, dpi: Int, c: Int, val v: (Int, Int) -> Int) : Page(w, h, dpi, dpi, c) { var y = 0; override fun read(row: ByteArray) { for (i in row.indices) row[i] = v(i, y).toByte(); y++ } }
        val media = Pcl5.media(PrintSetup(Language.PCL5, Paper.A4, 300, false, false))
        // 150 dpi to 300 dpi: each dot becomes four, at the same place in millimetres.
        val up = FittedPage(Flat(1240, 1754, 150, 1) { x, y -> if (x == 600 && y == 800) 0 else 255 }, media, false)
        val row = ByteArray(up.width)
        val black = ArrayList<Pair<Int, Int>>()
        repeat(up.height) { y -> up.read(row); row.indices.filter { row[it] == 0.toByte() }.forEach { black += it + media.x to y + media.y } }
        assertEquals(listOf(1200 to 1600, 1201 to 1600, 1200 to 1601, 1201 to 1601), black)
        // 600 to 300: the average of four.
        val down = FittedPage(Flat(4960, 7016, 600, 1) { x, y -> if ((x + y) % 2 == 0) 0 else 200 }, media, false)
        down.read(row); assertTrue(row.all { it.toInt() and 255 == 100 })
        // Colour to grey: green is lighter than blue.
        val grey = FittedPage(Flat(a4w, a4h, 300, 3) { i, _ -> if (i % 3 == 1) 255 else 0 }, media, false)
        grey.read(row); assertEquals(149, row[100].toInt() and 255)
        // A small photo keeps its size, in the middle.
        val small = FittedPage(Flat(600, 900, 300, 1) { _, _ -> 0 }, media, false)
        var count = 0; repeat(small.height) { small.read(row); count += row.count { it == 0.toByte() } }
        assertEquals(600 * 900, count)
    }

    @Test fun colourOnlyWhenPrinterAndPersonWantIt() {
        val doc = Make.pwg(a4w, a4h, channels = 3) { _, _ -> 0xff0000 }
        fun size(config: (ServerConfig) -> ServerConfig, vararg o: Attr) = Rig(config, FakeLink("MFG:HP;MDL:Color LaserJet;CMD:PJL,PCLXL;")).use { r -> r.print(doc, *o); r.finished(); r.link!!.bytes }
        // SetColorSpace: attribute 3 is 2 for RGB, 1 for grey.
        fun space(b: ByteArray) = String(b, Charsets.ISO_8859_1).substringAfter("\u00c0").let { _ -> (0 until b.size - 4).first { b[it] == 0xc0.toByte() && b[it + 2] == 0xf8.toByte() && b[it + 3] == 3.toByte() }.let { b[it + 1].toInt() } }
        assertEquals(2, space(size({ it })))
        assertEquals(1, space(size({ it }, Attr("print-color-mode", Tag.KEYWORD, "monochrome"))))
        assertEquals(1, space(size({ it.copy(colour = false) })))
    }

    @Test fun createJobThenSendDocumentWithGzip() = Rig().use { r ->
        val made = r.send(r.request(Op.CREATE_JOB))
        assertEquals("job-incoming", made.group(Tag.JOB)!!["job-state-reasons"]!!.string)
        val zipped = ByteArrayOutputStream().also { GZIPOutputStream(it).use { z -> z.write(Make.urf(a4w, a4h, pixel = picture)) } }.toByteArray()
        val sent = r.send(r.request(Op.SEND_DOCUMENT, Attr("job-id", Tag.INTEGER, 1), Attr("compression", Tag.KEYWORD, "gzip"), Attr("last-document", Tag.BOOLEAN, true)), zipped)
        assertEquals(Status.OK, sent.code)
        assertEquals(JobState.DONE, r.finished().state)
        checkPicture(readPcl(r.link!!.bytes).single())
    }

    @Test fun duplexCopiesStartOnFreshSheets() = Rig({ it.copy(duplex = true) }).use { r ->
        r.print(Make.pwg(a4w, a4h) { _, _ -> 0 }, Attr("sides", Tag.KEYWORD, "two-sided-long-edge"), Attr("copies", Tag.INTEGER, 2))
        r.finished()
        val s = String(r.link!!.bytes, Charsets.ISO_8859_1)
        assertEquals(2, Regex("\u001b&l1S").findAll(s).count())
        assertEquals("each copy is its own print, so page 1 is never on the back of the last page", 2, Regex("ENTER LANGUAGE").findAll(s).count())
    }

    @Test fun receiptPrintersSavePaper() = Rig(link = FakeLink("MFG:EPSON;MDL:TM-T20;CMD:ESC/POS;")).use { r ->
        r.print(Make.pwg(945, 3508) { _, y -> if (y in 100..200) 0 else 255 })
        assertEquals(JobState.DONE, r.finished().state)
        assertTrue("blank paper is not sent, got ${r.link!!.bytes.size}", r.link.bytes.size in 72 * 60..72 * 200)
    }

    @Test fun identicalJobsGiveIdenticalBytes() {
        val runs = List(2) { Rig().use { r -> r.print(Make.pwg(a4w, a4h, pixel = picture)); r.finished(); r.link!!.bytes } }
        assertArrayEquals(runs[0], runs[1])
    }
}
