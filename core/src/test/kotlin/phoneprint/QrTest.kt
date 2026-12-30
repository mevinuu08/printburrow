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
        assertTrue(ours.any { it.startsWith(expected) })
        assertTrue(sum(Qr.encode(address)) in ours)
    }
    @Test fun `a short address`() = check("http://192.168.1.20:8631", "37656274e687839683a8445a5185c798dccbefaabc0a31dbcc587637ea43ebae")
    @Test fun `an even shorter one`() = check("http://10.0.0.7:8631", "8f91610e50e4ae734b5b81c38f03934ddcd99dc4a885db7c297d7843a8973fe8")
    @Test fun `a long address`() = check("http://[fd12:3456:789a:1:2:3:4:5]:8631", "79e56839f7f0ab68f822d48987a1d392aa9f76053fbb008c347cf9e6e76676d7")

    /** The longest text that fits in each of the 25 sizes, and the start of what the other program makes of it. */
    @Test fun `every size, completely full`() = listOf(
        17 to "5859d0d5afa0", 32 to "5a0004e8ce9c", 53 to "814b38d399a9", 78 to "7d4264fafb14", 106 to "202a7843c148",
        134 to "e53b3c6450a0", 154 to "80726722dc2a", 192 to "9c4c1787fc95", 230 to "2e7aa8b249bd", 271 to "98ebcc82c9fb",
        321 to "0430370d0eb7", 367 to "45125e262ae5", 425 to "bc12a976d3de", 458 to "6f8e129d266a", 520 to "4f82571fa281",
        586 to "b6de042586e9", 644 to "53c3a74b9ea7", 718 to "a4f50c9a9753", 792 to "923ce48fd069", 858 to "617be496bd9a",
        929 to "3e7567e5d838", 1003 to "34a07ce8791d", 1091 to "197647bd52f1", 1171 to "003b26e93eee", 1273 to "e01899913b99",
    ).forEachIndexed { i, (length, expected) ->
        check("https://example.org/".let { if (length > 20) it + "a".repeat(length - 20) else "a".repeat(length) }, expected)
        org.junit.Assert.assertEquals(21 + 4 * i, Qr.encode("a".repeat(length)).size)
    }
    @Test fun `too long is refused`() {
        Qr.encode("a".repeat(Qr.LONGEST))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { Qr.encode("a".repeat(Qr.LONGEST + 1)) }
    }
}
