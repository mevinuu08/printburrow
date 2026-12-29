package app.printburrow

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.printburrow.ui.Kind
import app.printburrow.ui.Shape
import app.printburrow.ui.button
import app.printburrow.ui.card
import app.printburrow.ui.dp
import app.printburrow.ui.heading
import app.printburrow.ui.put
import app.printburrow.ui.row
import app.printburrow.ui.text
import app.printburrow.ui.toggle
import phoneprint.job.JobOptions
import java.io.IOException

/** Prints a PDF or photos from this phone itself: what other apps share, or a file picked in the main window. */
class ShareActivity : Activity() {
    private var copies = 1
    private var both = false
    private var mono = false
    private var fill = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val files = uris()
        if (files.isEmpty()) { toast("There is nothing to print here"); return finish() }
        val hub = Hub.of(this)
        Hub.wake(this)
        val a = hub.server.abilities()
        val names = files.map(::name)
        val photos = files.any { contentResolver.getType(it)?.startsWith("image/") == true }

        val sheet = card(Shape.CARD) {
            put(heading("Print"))
            put(text(if (names.size == 1) names[0] else "${names.size} files", 16.5f, R.color.soft).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, 4)
            put(row {
                put(text("Copies", 16.5f), weight = 1f)
                lateinit var number: TextView
                fun set(n: Int) { copies = n.coerceIn(1, 99); number.text = "$copies"; number.contentDescription = "$copies copies" }
                put(button("−", Kind.QUIET) { set(copies - 1) }.apply { contentDescription = "Fewer copies" })
                number = put(text("1", 20f, bold = true).apply { gravity = Gravity.CENTER; minWidth = dp(52); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
                put(button("+", Kind.QUIET) { set(copies + 1) }.apply { contentDescription = "More copies" })
            }, 14)
            if (a.duplex) put(toggle("Both sides of the paper", null, both) { both = it }, 6)
            if (a.colour) put(toggle("Black and white", null, mono) { mono = it }, 6)
            if (photos) put(toggle("Fill the whole page", "The edges of the photo may be cut off", fill) { fill = it }, 6)
            if (!hub.server.usable) put(text(if (hub.server.printerId == null) hub.server.absent.ifEmpty { "The printer is not plugged in" } + ". This will print when it is ready." else hub.server.verdict?.message ?: "", 15f, R.color.clay), 10)
            put(row {
                put(button("Cancel", Kind.QUIET) { finish() }, weight = 1f)
                if (hub.server.printerId == null || hub.server.usable) put(button("Print") { send(hub, files, names); }, 10, weight = 1.4f)
            }, 18)
        }
        val frame = FrameLayout(this).apply {
            setPadding(dp(14), dp(14), dp(14), dp(14)); setOnClickListener { finish() }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            sheet.isClickable = true
            addView(ScrollView(context).apply { addView(sheet) }, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels - dp(28), dp(560)), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            if (android.os.Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, i ->
                val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(s.left + dp(14), s.top + dp(14), s.right + dp(14), s.bottom + dp(14)); i
            }
        }
        setContentView(frame)
    }

    private var sending = false

    private fun send(hub: Hub, files: List<Uri>, names: List<String>) {
        if (sending) return
        sending = true
        val options = JobOptions(copies = copies, colour = !mono, duplex = both, fill = fill)
        val app = applicationContext
        // This window stays until everything is read: our right to read the files ends with it.
        Thread {
            var problem: String? = null
            files.forEachIndexed { i, u ->
                try { (app.contentResolver.openInputStream(u) ?: throw IOException("This file cannot be opened")).use { hub.server.submit(names[i], "This phone", "127.0.0.1", options, it) } }
                catch (e: IOException) { problem = e.message } catch (e: RuntimeException) { problem = "This file cannot be opened" }
            }
            runOnUiThread { toast(problem ?: "Sent to the printer"); finish() }
        }.start()
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_LONG).show()

    @Suppress("DEPRECATION")
    private fun uris(): List<Uri> {
        val all = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).uri } } ?: listOfNotNull(intent.data)
        }
        // Another app must not be able to make us print our own private files by naming them.
        return all.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }.take(20)
    }

    private fun name(u: Uri): String = try {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: RuntimeException) { null } ?: "Document"

    companion object {
        fun intent(c: Context, uris: List<Uri>) = Intent(c, ShareActivity::class.java).setAction(Intent.ACTION_VIEW).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
            clipData = android.content.ClipData.newRawUri("", uris[0]).also { d -> uris.drop(1).forEach { d.addItem(android.content.ClipData.Item(it)) } }
        }
    }
}
