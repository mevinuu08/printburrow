package phoneprint.device

import phoneprint.driver.Language

/** What a printer says about itself (IEEE 1284 device ID), such as "MFG:HP;MDL:LaserJet 4;CMD:PCL,PJL;". */
class DeviceId(val raw: String) {
    private val fields = raw.split(';').mapNotNull {
        val c = it.indexOf(':')
        if (c <= 0) null else it.substring(0, c).trim().uppercase() to it.substring(c + 1).trim()
    }.toMap()

    val maker get() = clean(fields["MFG"] ?: fields["MANUFACTURER"] ?: "")
    val model get() = clean(fields["MDL"] ?: fields["MODEL"] ?: fields["DES"] ?: fields["DESCRIPTION"] ?: "")
    val commands: List<String> get() = (fields["CMD"] ?: fields["COMMAND SET"] ?: "").split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
    val name: String get() {
        val nice = when (maker.uppercase()) { "HEWLETT-PACKARD", "HP" -> "HP"; else -> maker }
        val m = if (model.startsWith("hp ", ignoreCase = true) && nice == "HP") model.drop(3) else model
        return if (m.isEmpty()) nice else if (nice.isEmpty() || m.startsWith(nice, ignoreCase = true)) m else "$nice $m"
    }

    companion object {
        private fun clean(s: String) = s.filter { it.code in 32..126 }.trim().take(60)

        /** The USB answer starts with its own length, which some printers get wrong or leave out. */
        fun fromUsb(b: ByteArray): DeviceId {
            val text = String(b, Charsets.ISO_8859_1)
            val start = if (b.size > 2 && (b[0].toInt() in 0..31 || b[1].toInt() !in 32..126)) 2 else 0
            return DeviceId(text.substring(minOf(start, text.length)).substringBefore('\u0000').trim())
        }
    }
}

enum class Support { YES, MAYBE, NO, UNKNOWN }

/**
 * Whether we can print on it, how, and what to tell the person.
 *
 * [languages] is in order of preference; the first is used unless the user picks another.
 */
data class Verdict(val support: Support, val languages: List<Language>, val message: String, val pjl: Boolean = false, val colour: Boolean = false) {
    val language get() = languages.firstOrNull()
}

object Identify {
    private val inkjet = Regex("DESKJET|OFFICEJET|PHOTOSMART|\\bPSC\\b|DESIGNJET|INK TANK|SMART TANK|\\bENVY\\b|COPIER", RegexOption.IGNORE_CASE)
    private val colourName = Regex("COLOU?R|MAGICOLOR|\\bCLJ|\\bHL-?\\d{4}C|\\b(MFC|DCP)-?9\\d{3}C|\\bC\\d{4}DN|\\bCLP|\\bCLX|BIZHUB C\\d", RegexOption.IGNORE_CASE)

    /** Private languages, with the name people know them by. */
    private val private = listOf(
        "ZJS" to "ZjStream", "XQX" to "XQX", "ACL" to "a private HP language", "LAVAFLOW" to "a private Konica Minolta language",
        "ESCPL2" to "Epson ESC/P-R", "ESCPR" to "Epson ESC/P-R", "ESCP" to "Epson ESC/P", "BJ" to "a private Canon language",
        "CAPT" to "Canon CAPT", "UFR" to "Canon UFR II", "LIPS" to "Canon LIPS", "CPCA" to "a private Canon language", "BSCC" to "a private Canon language", "IVEC" to "a private Canon language",
        "SPL" to "Samsung SPL", "GDI" to "a Windows-only language (GDI)", "LDL" to "a private HP language", "SCP" to "a private HP language",
        "VLINK" to "a private HP language", "JR4" to "a private HP language", "PCL3GUI" to "a private HP inkjet language", "PCLM" to "PCLm",
        "HBPL" to "a private Dell/Fuji Xerox language", "PRPXL" to "a private Ricoh language", "RPCS" to "Ricoh RPCS", "DDST" to "Ricoh DDST",
        "LNPAP" to "a private Lexmark language", "LOWENDLEX" to "a private Lexmark language", "PRINTGEAR" to "PrintGear", "HIPERWINDOWS" to "a private Oki language",
        "PT-CBP" to "a Brother label language", "ZPL" to "a label printer language", "EPL" to "a label printer language", "TSPL" to "a label printer language",
    )

    fun postscript(c: String) = c.startsWith("POST") || c.startsWith("PS") && c.drop(2).all { it.isDigit() } || c.startsWith("ADOBE") || c == "KPDL" || c == "BR-SCRIPT"
    fun pclXl(c: String) = c.replace(Regex("[ -]"), "").let { it.startsWith("PCLXL") || it.startsWith("PCL6") || it.endsWith("ENHANCEDPCL6") }
    fun pcl5(c: String) = c == "PCL" || c.replace(" ", "").let { it.startsWith("PCL5") || it.startsWith("PCL4") || it.startsWith("HPENHANCEDPCL5") || it.startsWith("ENHANCEDPCL5") }
    private fun brother(c: String) = c == "HBP" || c == "XL2HB"
    private fun receipt(c: String) = c.startsWith("ESC/POS") || c.startsWith("ESCPOS") || c == "EPSON-ESC/POS"

    /** Not page languages: ways to talk about jobs, ink levels and the like. */
    private val chatter = setOf("PJL", "EJL", "PML", "MLC", "NPAP", "BDC", "D4", "D4PX", "DYN", "DW-PCL", "DW-", "BIDI-ECP", "ECP18", "NA", "NONE", "AUTOMATIC", "HTTP", "MIME", "SCL")

    fun check(id: DeviceId): Verdict {
        val cmds = id.commands
        val name = id.name.ifEmpty { "This printer" }
        val colour = colourName.containsMatchIn(id.model) || cmds.any { it.startsWith("PCL5C") }
        val found = ArrayList<Language>()
        if (cmds.any(::pcl5)) found += Language.PCL5
        if (cmds.any(::pclXl)) found += Language.PCLXL
        if (cmds.any(::postscript)) found += Language.POSTSCRIPT
        if (cmds.any(::brother)) found += Language.BROTHER
        if (cmds.any(::receipt)) found += Language.ESCPOS
        if (colour) found.sortBy { if (it.colour) 0 else 1 }
        val pjl = cmds.any { it == "PJL" }
        if (inkjet.containsMatchIn(id.model) && found == listOf(Language.PCL5)) {
            return Verdict(Support.MAYBE, found, "$name is an inkjet. Some of these understand our simplest mode, in black and white only. Print the test page to find out.", pjl)
        }
        if (found.isNotEmpty()) return Verdict(Support.YES, found, "$name should work, using ${found[0].label}.", pjl, colour)
        val known = private.firstOrNull { (code, _) -> cmds.any { it.startsWith(code) } }
        return when {
            known != null -> Verdict(Support.NO, emptyList(), "$name only understands ${known.second}. This app cannot speak it, so nothing will be sent to the printer.", pjl)
            cmds.any { it !in chatter } -> Verdict(Support.NO, emptyList(), "$name uses a language this app does not know (${cmds.joinToString(", ").take(60)}). Nothing will be sent to the printer.", pjl)
            else -> Verdict(Support.UNKNOWN, emptyList(), "$name does not say which language it understands. If its manual or box mentions PCL, PostScript or ESC/POS, choose that below and print the test page.")
        }
    }
}
