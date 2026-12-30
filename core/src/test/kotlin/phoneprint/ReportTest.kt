package phoneprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import phoneprint.device.DeviceId
import phoneprint.driver.Language
import phoneprint.job.JobState
import java.net.URLDecoder

class ReportTest {
    private val id = "MFG:Hewlett-Packard;MDL:HP LaserJet 4;CMD:PJL,PCL;CLS:PRINTER;SN:CNB1234567;SERN:SECRET99;DES:HP LaserJet CNB1234567;LEDMDIS:USB#FF;"
    private fun report(t: Trial, outcome: Outcome = Outcome.GOOD, note: String = "") = Report(t, outcome, "samsung SM-G900F", "6.0.1", "1.3", note)

    @Test fun `after a test page`() = Rig({ it.copy(name = "Annas printer", language = Language.PCL5) }, FakeLink(id)).use { r ->
        assertNull(r.server.trial)
        r.server.printTestPage()
        r.await { r.server.trial!!.job!!.state.finished }
        val trial = r.server.trial!!
        assertEquals(JobState.DONE, trial.job!!.state)
        // Someone who reports later may have unplugged the printer.
        r.server.disconnect()
        val p = report(trial)
        assertEquals("Works: HP LaserJet 4 on samsung SM-G900F", p.title)
        assertEquals("""
            Result: It came out right
            Printer: HP LaserJet 4
            The printer says: MFG:Hewlett-Packard;MDL:HP LaserJet 4;CMD:PJL,PCL;CLS:PRINTER;
            Language: ${Language.PCL5.label} (chosen by hand)
            Test page: Printed, 1 page. 300 dpi, A4, black and white
            Phone: samsung SM-G900F
            Android: 6.0.1
            Printburrow: 1.3
        """.trimIndent(), p.text)
    }

    @Test fun `nothing in it names this one printer, network or document`() = Rig({ it.copy(name = "Annas printer") }, FakeLink(id)).use { r ->
        r.print("%PDF 1".toByteArray()); r.finished()
        r.server.printTestPage()
        val all = Outcome.values().joinToString { report(r.server.trial!!, it).run { title + text + link } } + report(r.server.now()).text
        for (secret in listOf("CNB1234567", "SECRET99", "Anna", "anna", "letter", "127.0.0.1", r.server.config.uuid, "SN:", "LEDM")) assertFalse(secret, secret in all)
    }

    @Test fun `without a test page or a printer`() = Rig(link = null).use { r ->
        val p = report(r.server.now(), Outcome.UNSEEN)
        assertEquals("Not seen: samsung SM-G900F", p.title)
        assertEquals("Result: The phone does not see the printer\nPhone: samsung SM-G900F\nAndroid: 6.0.1\nPrintburrow: 1.3", p.text)
    }

    @Test fun `a printer nobody can use`() = Rig(link = FakeLink("MFG:Canon;MDL:LBP2900;CMD:CAPT;SN:1;")).use { r ->
        val p = report(r.server.now(), Outcome.UNKNOWN)
        assertTrue(p.text, "Language: none" in p.text && "CMD:CAPT;" in p.text)
        assertEquals("Not supported: Canon LBP2900 on samsung SM-G900F", p.title)
    }

    @Test fun `the link holds the same words, whatever is in them`() = Rig(link = FakeLink("MFG:A&B;MDL:X#1?=+%;CMD:PCL;")).use { r ->
        val p = report(r.server.now(), Outcome.OTHER, " Wie schön & 100% <b> #5\nசரி ")
        val (title, body) = Regex("https://github\\.com/mevinuu08/printburrow/issues/new\\?title=([^&#]*)&body=([^&#]*)").matchEntire(p.link)!!.destructured
        assertEquals(p.title, URLDecoder.decode(title, "UTF-8"))
        assertEquals(p.text, URLDecoder.decode(body, "UTF-8"))
        assertTrue(p.text.endsWith("Note: Wie schön & 100% <b> #5\nசரி"))
    }

    @Test fun `an ordinary report fits in a square code`() {
        val t = Trial(null, DeviceId("MFG:" + "M".repeat(30) + ";MDL:" + "D".repeat(50) + ";CMD:" + "PCL5E,".repeat(12) + ";CLS:PRINTER;"), "03f0:2b17", Language.POSTSCRIPT, true, 600, phoneprint.raster.Paper.LETTER, true)
        val p = report(t, Outcome.LOOK, "The left side is a little darker than the right side.")
        assertTrue("${p.link.length}", p.link.length <= Qr.LONGEST)
        assertTrue(report(t, note = "x".repeat(5000)).text.length < 900)
    }

    @Test fun `an endless answer from a printer is cut short`() {
        val s = DeviceId("MFG:X;MDL:Y;CMD:" + "`<img>\u0007,".repeat(200) + ";").anonymous
        assertTrue(s, s.length < 250 && s.all { it.code in 32..126 })
    }
}
