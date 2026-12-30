package phoneprint

import phoneprint.device.DeviceId
import phoneprint.driver.Language
import phoneprint.job.Job
import phoneprint.raster.Paper
import java.net.URLEncoder

/** What was on the cable, and how it was printed on, at the moment of a test page. The printer may be unplugged by the time someone reports. */
class Trial(
    /** The test page, if there was one. */
    val job: Job?, val printer: DeviceId?, val port: String, val language: Language?, val byHand: Boolean, val dpi: Int, val paper: Paper, val colour: Boolean,
)

/** How a test page can come out, for people to choose from. */
enum class Outcome(val label: String, val title: String, val hint: String = "") {
    GOOD("It came out right", "Works"),
    SIGNS("Strange signs", "Strange signs", "Switch the printer off, so it stops. Then choose another printer language in Settings and print the test page again."),
    CUT("Something is missing or cut off", "Missing parts", "Is the paper size in Settings the size that is in the printer?"),
    LOOK("Too dark, too light or wrong colours", "Wrong shades", "If ink or toner is low, other documents will look like this too."),
    NOTHING("Nothing came out", "Nothing came out", "Look for a blinking light on the printer, and try switching it off and on once."),
    UNKNOWN("The app cannot use my printer", "Not supported"),
    UNSEEN("The phone does not see the printer", "Not seen", "Try another adapter first: some only charge. Some phones have \"OTG connection\" in their settings, which must be on."),
    OTHER("Something else", "Problem"),
}

/**
 * A short report about a printer, for people to read and then send themselves. The app never sends it.
 * It names the kinds of things, never this one: no serial number, network address, printer name or document.
 */
class Report(private val trial: Trial, val outcome: Outcome, private val phone: String, private val android: String, private val app: String, note: String = "") {
    private val note = note.trim().take(NOTE)
    private val printer = trial.printer?.name?.ifEmpty { null } ?: "no printer"

    val title = "${outcome.title}: " + if (trial.printer == null) phone else "$printer on $phone"

    val text: String = buildList {
        add("Result" to outcome.label)
        if (trial.printer != null) add("Printer" to printer)
        if (trial.port.isNotEmpty()) add("USB number" to trial.port)
        trial.printer?.anonymous?.takeIf { it.isNotEmpty() }?.let { add("The printer says" to it) }
        if (trial.printer != null) add("Language" to (trial.language?.let { it.label + if (trial.byHand) " (chosen by hand)" else "" } ?: "none"))
        trial.job?.let { add("Test page" to "${it.words.trimEnd('.')}. ${trial.dpi} dpi, ${trial.paper.label}, ${if (trial.colour) "colour" else "black and white"}") }
        add("Phone" to phone)
        add("Android" to android)
        add("Printburrow" to app)
        if (this@Report.note.isNotEmpty()) add("Note" to this@Report.note)
    }.joinToString("\n") { (what, value) -> "$what: $value" }

    /** GitHub's page for a new report, already filled in. Nothing is posted until the person does that there. */
    val link = "$PAGE/new?title=${code(title)}&body=${code(text)}"

    companion object {
        const val PAGE = "https://github.com/mevinuu08/printburrow/issues"
        const val NOTE = 300
        private fun code(s: String) = URLEncoder.encode(s, "UTF-8")
    }
}
