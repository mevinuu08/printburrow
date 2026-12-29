package phoneprint

import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** The numbers come from another program: qrencode -8 -l L -m 0 -t ASCII -o - ADDRESS | sha256sum */
class QrTest {
    private fun check(address: String, expected: String) {
        fun sum(code: Array<BooleanArray>): String {
            val drawn = code.joinToString("") { row -> row.joinToString("") { if (it) "##" else "  " } + "\n" }
            return MessageDigest.getInstance("SHA-256").digest(drawn.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        // Programs may choose a different one of the eight patterns.
        val ours = Qr.drawings(address).map(::sum)
        assertTrue(expected in ours)
        assertTrue(sum(Qr.encode(address)) in ours)
    }
    @Test fun `a short address`() = check("http://192.168.1.20:8631", "37656274e687839683a8445a5185c798dccbefaabc0a31dbcc587637ea43ebae")
    @Test fun `an even shorter one`() = check("http://10.0.0.7:8631", "8f91610e50e4ae734b5b81c38f03934ddcd99dc4a885db7c297d7843a8973fe8")
    @Test fun `a long address`() = check("http://[fd12:3456:789a:1:2:3:4:5]:8631", "79e56839f7f0ab68f822d48987a1d392aa9f76053fbb008c347cf9e6e76676d7")
}
