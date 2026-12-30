package app.printburrow

import android.content.Intent
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.printburrow.ui.Kind
import app.printburrow.ui.Shape
import app.printburrow.ui.button
import app.printburrow.ui.card
import app.printburrow.ui.choice
import app.printburrow.ui.column
import app.printburrow.ui.dp
import app.printburrow.ui.heading
import app.printburrow.ui.pebble
import app.printburrow.ui.put
import app.printburrow.ui.text
import app.printburrow.ui.tint
import phoneprint.Outcome
import phoneprint.Qr
import phoneprint.Report
import phoneprint.Trial

/** What someone is writing about a printer. */
class Letter(val trial: Trial, var outcome: Outcome?, var note: String = "")

/**
 * "How did it go?": the person says it, reads the whole report, and posts it themselves on GitHub. The app sends nothing.
 * The browser of an old phone is often too old for GitHub, so there is also a code to scan with another one.
 */
class Letters(private val a: MainActivity) {
    private val letter = a.hub.letter ?: Letter(a.hub.server.now(), null).also { a.hub.letter = it }
    private val advice = a.column()
    private val rest = a.column()
    private lateinit var words: TextView
    private lateinit var picture: LinearLayout
    private var shown = ""

    private fun report() = Report(letter.trial, letter.outcome!!, phone(), Build.VERSION.RELEASE, BuildConfig.VERSION_NAME, letter.note)

    fun fill(c: LinearLayout) = with(a) {
        val t = letter.trial
        val options = when {
            t.printer == null -> listOf(Outcome.UNSEEN, Outcome.OTHER)
            t.language == null -> listOf(Outcome.UNKNOWN, Outcome.OTHER)
            else -> listOf(Outcome.GOOD, Outcome.SIGNS, Outcome.CUT, Outcome.LOOK, Outcome.NOTHING, Outcome.OTHER)
        }
        if (letter.outcome !in options) letter.outcome = null
        c.put(card {
            put(heading(t.printer?.name?.ifEmpty { null } ?: "What happened?", 20f))
            put(text("Choose what fits best.", 15f, R.color.soft), 4)
            put(choice(options.map { it to it.label }, letter.outcome) { letter.outcome = it; refresh() }, 10)
            put(advice)
        }, 14)
        c.put(rest)
        rest.put(card(Shape.CARD2) {
            put(heading("The whole report", 20f))
            words = put(text("", 14.5f).apply { setTextIsSelectable(true); background = pebble(tint(R.color.sand), Shape.CHIP); setPadding(dp(14), dp(11), dp(14), dp(11)) }, 10)
            put(text("There is no serial number, network address or document in it.", 14.5f, R.color.soft), 8)
            put(text("Anything to add?", 15f, R.color.soft), 14)
            put(EditText(a).apply {
                setText(letter.note); hint = "For example: the left side is too light"; textSize = 16f; setTextColor(tint(R.color.ink)); setHintTextColor(tint(R.color.soft))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; gravity = Gravity.TOP or Gravity.START
                minHeight = dp(52); maxLines = 5; filters = arrayOf(InputFilter.LengthFilter(Report.NOTE)); contentDescription = "Anything to add to the report"
                background = pebble(tint(R.color.sand), Shape.CHIP); setPadding(dp(14), dp(10), dp(14), dp(10))
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable) { letter.note = s.toString(); a.hub.main.removeCallbacks(later); a.hub.main.postDelayed(later, 400) }
                    override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
                })
            }, 6)
        }, 12)
        rest.put(card(Shape.CARD, R.color.sprout) {
            put(heading("Post it", 20f))
            put(text("Reports are on the app's page at GitHub, where everyone can read them. You need a free account there. The page opens with the report filled in, and nothing is posted until you press the green button.", 15.5f), 6)
            picture = put(column(), 14)
            put(button("Open GitHub on this phone") { told(); open(report().link) }, 14)
            put(button("Share the text", Kind.WARM) {
                told()
                val r = report()
                go(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, r.title).putExtra(Intent.EXTRA_TEXT, r.title + "\n\n" + r.text), null))
            }, 10)
        }, 12)
        refresh()
    }

    private val later = Runnable { refresh() }

    /** After good news about a printer, its next test pages do not ask again. */
    private fun told() { if (letter.outcome == Outcome.GOOD) a.hub.settings.hide("told ${letter.trial.printer?.name}") }

    private fun refresh() {
        val o = letter.outcome
        rest.visibility = if (o == null) View.GONE else View.VISIBLE
        advice.removeAllViews()
        if (o == null) return
        if (o.hint.isNotEmpty()) {
            advice.put(a.text(o.hint, 15.5f, R.color.clay), 12)
            if (o == Outcome.SIGNS || o == Outcome.CUT) advice.put(a.button("Settings", Kind.QUIET) { a.show(Place.SETTINGS) }, 10)
        }
        val r = report()
        if (r.link == shown) return
        shown = r.link
        words.text = r.text
        picture.removeAllViews()
        if (r.link.length > Qr.LONGEST) return
        picture.put(a.text("With another phone: scan this.", 15.5f, bold = true))
        // Four squares of white all around. Whole pixels for each square, so that a camera can read even a full one.
        val room = minOf(a.resources.displayMetrics.widthPixels - a.dp(80), a.dp(330))
        picture.addView(codePicture(a, r.link, "Square code that opens the filled-in report on another phone", room), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = a.dp(10) })
    }

    private fun phone(): String = if (Build.MODEL.startsWith(Build.MANUFACTURER, true)) Build.MODEL else "${Build.MANUFACTURER} ${Build.MODEL}"
}
