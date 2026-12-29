package phoneprint

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import phoneprint.device.DeviceId
import phoneprint.device.Identify
import phoneprint.device.StartupFile
import phoneprint.device.Support
import phoneprint.driver.Language
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/** The file that some HP lasers need after switching on. All files here are made up: HP's own are not ours to copy. */
class StartupTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun tar(vararg f: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        for ((name, b) in f) {
            val h = ByteArray(512)
            name.toByteArray().copyInto(h); "%011o".format(b.size).toByteArray().copyInto(h, 124); h[156] = '0'.code.toByte(); "ustar".toByteArray().copyInto(h, 257)
            write(h); write(b); write(ByteArray((512 - b.size % 512) % 512))
        }
        write(ByteArray(1024))
    }.toByteArray()
    private fun acl(n: Int) = "\u001b%-12345X@PJL ENTER LANGUAGE=ACL\r\nfile $n".toByteArray()
    private fun refused(b: ByteArray, name: String = "sihp1020.dl", model: String = "1020"): String =
        try { StartupFile.find(b.inputStream(), name, model); fail("accepted"); "" } catch (e: IOException) { e.message!! }

    @Test fun `bare programs are wrapped as arm2hpdl does`() {
        val elf = "\u007fELF".toByteArray() + ByteArray(5000) { (it * 7 + it / 256).toByte() }
        assertEquals("df8f58d4e8575ae74dc7f56b8fdb7d19f97ab2c08316c62eee6565d3481d19e0", sha(StartupFile.find(elf.inputStream(), "sihp1020.img", "1020")))
        val twenty = "20".toByteArray() + ByteArray(3000) { (it * 11).toByte() }
        assertEquals("b5576114f9e47e6dc39f1b35be4f3b69e819738c4b26e9a8044f1511be676218", sha(StartupFile.find(twenty.inputStream(), "sihpP1005.img", "P1005")))
    }

    @Test fun `the right file is taken from HP's package`() {
        val inside = tar("./license.txt" to ByteArray(700), "./hp_laserjet_1018.fw.gz" to gz(acl(18)), "./hp_laserjet_p1505n.fw.gz" to gz(acl(99)),
            "./hp_laserjet_p1505.fw.gz" to gz(acl(15)), "./hp_laserjet_p1005.fw.gz" to gz(acl(5)), "./hp_laserjet_1020.fw.gz" to gz(acl(20)))
        val run = "#!/bin/sh\n# a script \u001f in between\necho hello\n".toByteArray() + gz(inside)
        for ((model, n) in listOf("1018" to 18, "1020" to 20, "P1005" to 5, "P1007" to 5, "P1505" to 15)) {
            assertArrayEquals(model, acl(n), StartupFile.find(run.inputStream(), "hplip-3.26.10-plugin.run", model))
            assertArrayEquals(model, acl(n), StartupFile.find(gz(inside).inputStream(), "x.tar.gz", model))
        }
        assertTrue(refused(run, "hplip.run", "P1006").contains("nothing for the P1006"))
        assertTrue(refused(run.copyOf(run.size / 2), "hplip.run").isNotEmpty())
        assertArrayEquals(acl(1), StartupFile.find(gz(acl(1)).inputStream(), "hp_laserjet_1020.fw.gz", "1020"))
    }

    @Test fun `anything else is refused`() {
        assertTrue(refused(acl(1), "sihp1018.dl").contains("not the file for the 1020"))
        assertTrue(refused(acl(1), "holiday.pdf").contains("not the file"))
        assertTrue(refused("%PDF-1.4 not a printer file".toByteArray()).contains("not a start-up file"))
        assertTrue(refused(ByteArray(0)).isNotEmpty())
        assertTrue(refused("#!/bin/sh\nrm -rf /\n".toByteArray(), "x.run").contains("not HP's"))
        assertTrue(refused(acl(1) + ByteArray(5 shl 20)).contains("too large"))
        // 300 MB of nothing packed into 300 kB
        val bomb = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { g -> g.write(tar("big" to ByteArray(0)).copyOf(512).also { "%011o".format(300L shl 20).toByteArray().copyInto(it, 124) }); val z = ByteArray(1 shl 20); repeat(300) { g.write(z) } } }.toByteArray()
        assertTrue(refused(bomb, "x.tar.gz").contains("too large"))
    }

    @Test fun `only printers that wait for it are asked for it`() {
        fun id(m: String, more: String = "") = DeviceId("MFG:Hewlett-Packard;MDL:$m;CMD:ACL;CLS:PRINTER;$more")
        assertEquals("1020", StartupFile.neededBy(id("HP LaserJet 1020")))
        assertNull(StartupFile.neededBy(id("HP LaserJet 1020", "FWVER:20050309;")))
        assertNull(StartupFile.neededBy(id("HP LaserJet P1505n")))
        assertNull(StartupFile.neededBy(id("HP LaserJet M1005")))
        for ((m, l, s) in listOf(Triple("HP LaserJet 1020", Language.HPZJS, Support.YES), Triple("HP LaserJet Professional P1102w", Language.HPZJS, Support.YES), Triple("HP LaserJet P1007", Language.HPXQX, Support.YES),
            Triple("HP LaserJet M1005", Language.HPXQX, Support.YES), Triple("HP LaserJet Professional P1108", Language.HPZJS, Support.MAYBE), Triple("HP LaserJet Professional M1136 MFP", Language.HPXQX, Support.MAYBE))) {
            val v = Identify.check(id(m)); assertEquals(m, l, v.language); assertEquals(m, s, v.support)
        }
        assertEquals(Support.NO, Identify.check(id("hp LaserJet 1005 series")).support)
        assertEquals(Support.NO, Identify.check(id("HP Color LaserJet 1600")).support)
        assertEquals(Language.PCL5, Identify.check(DeviceId("MFG:HP;MDL:HP LaserJet P2035n;CMD:PCL,PJL;")).language)
    }
}
