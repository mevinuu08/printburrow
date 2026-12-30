package app.printburrow

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import app.printburrow.ui.Kind
import app.printburrow.ui.Shape
import app.printburrow.ui.act
import app.printburrow.ui.button
import app.printburrow.ui.card
import app.printburrow.ui.column
import app.printburrow.ui.dp
import app.printburrow.ui.heading
import app.printburrow.ui.pebble
import app.printburrow.ui.pressable
import app.printburrow.ui.put
import app.printburrow.ui.row
import app.printburrow.ui.text
import app.printburrow.ui.tint
import phoneprint.job.Job
import phoneprint.job.JobState
import java.net.Inet4Address

enum class Place { HOME, DEVICES, SETTINGS, GUIDE, REPORT }

/** The one window of the app. Each place is built from scratch when shown; Home is rebuilt when something changes. */
class MainActivity : Activity() {
    lateinit var hub: Hub; private set
    private lateinit var frame: FrameLayout
    private var place = Place.HOME
    private var choosing = false
    private val unseen = Runnable { hub.visible = false; hub.changed() }
    private var picture: app.printburrow.ui.Burrow? = null
    private var lower: LinearLayout? = null
    private var title: android.widget.TextView? = null
    private var line: android.widget.TextView? = null
    private var drawn = ""
    private val redraw: () -> Unit = { if (place == Place.HOME) home() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        hub = Hub.of(this)
        frame = FrameLayout(this)
        frame.setBackgroundColor(tint(R.color.ground))
        setContentView(frame)
        bars()
        place = state?.getString("place")?.let { Place.valueOf(it) } ?: Place.HOME
        show(place)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && state == null) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    /** Draws behind the system bars and keeps the content clear of them. */
    @Suppress("DEPRECATION")
    @SuppressLint("InlinedApi")
    private fun bars() {
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 23) {
            window.statusBarColor = tint(R.color.ground)
            var f = if (night) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26) { window.navigationBarColor = tint(R.color.ground); if (!night) f = f or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR }
            window.decorView.systemUiVisibility = f
        }
        if (Build.VERSION.SDK_INT >= 30) frame.setOnApplyWindowInsetsListener { v, i ->
            val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(s.left, s.top, s.right, s.bottom)
            WindowInsets.CONSUMED
        }
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("place", place.name) }
    override fun onStart() { super.onStart(); choosing = false; hub.main.removeCallbacks(unseen); hub.visible = true; hub.listen(redraw); Hub.wake(this); hub.service?.lookAgain(); drawn = ""; redraw() }
    // No notification on top of the list of files, about what the person is just doing.
    override fun onUserInteraction() { super.onUserInteraction(); picture?.stir() }
    override fun onStop() { hub.visible = choosing && !isFinishing; if (hub.visible) hub.main.postDelayed(unseen, 120_000); hub.forget(redraw); super.onStop() }
    override fun onNewIntent(i: Intent) { super.onNewIntent(i); hub.service?.lookAgain() }
    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) { drawn = ""; redraw() }

    @Deprecated("Deprecated in Java")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() { @Suppress("DEPRECATION") if (place != Place.HOME) show(Place.HOME) else super.onBackPressed() }

    fun show(p: Place) {
        place = p
        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        val middle = FrameLayout(this).apply { clipChildren = false }
        val content = column { setPadding(dp(20), dp(14), dp(20), dp(36)); clipToPadding = false; clipChildren = false }
        // On a tablet the lines would become too long to read.
        val wide = resources.displayMetrics.widthPixels > dp(640)
        middle.addView(content, FrameLayout.LayoutParams(if (wide) dp(600) else FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER_HORIZONTAL))
        scroll.addView(middle)
        picture = null; lower = null; drawn = ""
        when (p) {
            Place.HOME -> {
                // The picture reaches the edges of the screen.
                picture = content.put(app.printburrow.ui.Burrow(this))
                (picture!!.layoutParams as LinearLayout.LayoutParams).let { val side = dp(20) + if (wide) (resources.displayMetrics.widthPixels - dp(600) + 1) / 2 else 0; it.setMargins(-side, -dp(10), -side, 0) }
                title = content.put(heading("", 30f).apply { gravity = android.view.Gravity.CENTER; if (Build.VERSION.SDK_INT >= 19) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, 10)
                line = content.put(text("", 16.5f, R.color.soft).apply { gravity = android.view.Gravity.CENTER }, 4)
                lower = content.put(column())
                home()
            }
            Place.DEVICES -> { back(content, "Print from your devices"); Devices(this).fill(content) }
            Place.SETTINGS -> { back(content, "Settings"); Choices(this).fill(content) }
            Place.GUIDE -> { back(content, "Help"); Guide(this).fill(content) }
            Place.REPORT -> { back(content, "How did it go?"); Letters(this).fill(content) }
        }
        frame.removeAllViews()
        frame.addView(scroll)
        if (p != Place.HOME || drawn.isNotEmpty()) { content.alpha = 0f; content.translationY = dp(14).toFloat(); content.animate().alpha(1f).translationY(0f).setDuration(220).start() }
    }

    private fun back(content: LinearLayout, name: String) {
        content.put(row {
            put(text("‹", 34f, R.color.leaf).apply {
                contentDescription = "Back"; gravity = android.view.Gravity.CENTER; minWidth = dp(48); minHeight = dp(48); includeFontPadding = false
                background = pressable(pebble(tint(R.color.sprout), Shape.CHIP), Shape.CHIP); act { show(Place.HOME) }
            })
            put(heading(name, 25f), 14, weight = 1f)
        })
    }

    // ---- Home ----

    private fun home() {
        val into = lower ?: return
        val s = Status.of(hub)
        picture?.mood = s.mood
        if (title!!.text.toString() != s.title) title!!.text = s.title
        if (line!!.text.toString() != s.text) line!!.text = s.text
        val jobs = hub.server.queue.list().reversed()
        val waiting = jobs.filter { it.state == JobState.HELD }.distinctBy { it.client }
        // Only rebuild when something really differs, so that a finger on a button is not disturbed.
        val key = "${s.mood}${s.title}${hub.server.usable}${hub.server.announcedName}${hub.server.addresses}${hub.networkProblem}" + jobs.joinToString { "${it.id}${it.words}${it.state}" } + needs() + hub.server.queue.paused + hub.judged
        if (key == drawn) return
        drawn = key
        into.removeAllViews()

        waiting.forEach { into.put(askCard(it), 18) }
        action(s)?.let { into.put(it, 18) }
        unjudged()?.let { into.put(judgeCard(it), 18) }
        if (s.mood != Mood.ASLEEP) {
            into.put(devicesCard(), 18)
            if (jobs.isNotEmpty()) into.put(jobsCard(jobs), 14)
            into.put(row {
                put(button("Print a file", Kind.QUIET, ::pick), weight = 1f)
                if (hub.server.usable) put(button("Test page", Kind.QUIET) { Thread { quietly { hub.server.printTestPage() } }.start() }, 10, weight = 1f)
            }, 14)
        }
        needs().forEach { into.put(needCard(it), 14) }
        into.put(row {
            put(button("Settings", Kind.QUIET) { show(Place.SETTINGS) }, weight = 1f)
            put(button("Help", Kind.QUIET) { show(Place.GUIDE) }, 10, weight = 1f)
        }, 10)
        if (s.mood != Mood.ASLEEP) into.put(text("Switch printing off", 15f, R.color.soft).apply {
            gravity = android.view.Gravity.CENTER; minHeight = dp(48); background = pressable(pebble(0, Shape.BUTTON), Shape.BUTTON)
            act { hub.settings.on = false; Hub.wake(this@MainActivity) }
        }, 8)
    }

    /** The one button that solves what the title says, if there is one. */
    private fun action(s: Status): View? = when {
        s.mood == Mood.ASLEEP -> button("Switch printing on") { hub.settings.on = true; Hub.wake(this) }
        hub.cable == Cable.NEEDS_PERMISSION -> button("Allow") { hub.service?.lookAgain() }
        hub.cable == Cable.NEEDS_FILE -> fileCard()
        hub.cable == Cable.DISC_MODE || hub.cable == Cable.NO_USB_HOST -> button("How to fix this", Kind.WARM) { show(Place.GUIDE) }
        hub.cable == Cable.NOTHING -> button("Which cable do I need?", Kind.QUIET) { show(Place.GUIDE) }
        hub.server.printerId != null && !hub.server.usable -> button("Choose the language myself", Kind.WARM) { show(Place.SETTINGS) }
        hub.server.queue.paused -> button("Continue printing") { hub.server.queue.paused = false }
        else -> null
    }

    private fun fileCard() = card(Shape.CARD2, R.color.sand) {
        put(heading("Where to get it", 20f))
        put(text("The file belongs to HP, so it cannot come with this app. HP offers it for free. On the page that opens, scroll to the end and tap the last name that ends in \"plugin.run\" (about 11 MB). Then come back and choose the downloaded file.", 15.5f), 6)
        put(button("Get HP's file", Kind.QUIET) { open(phoneprint.device.StartupFile.SOURCE) }, 14)
        put(button("Choose the file") { go(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 3) }, 10)
    }

    private fun takeFile(uri: Uri) {
        val model = Regex("\\bP?\\d{4}\\b").find(hub.cableName)?.value?.uppercase() ?: return
        say("Reading the file")
        Thread {
            val answer = try {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: ""
                contentResolver.openInputStream(uri)?.use { hub.startupFile(model, it, name) } ?: throw java.io.IOException("The file cannot be opened")
                "Saved. The printer gets it each time it is switched on."
            } catch (e: java.io.IOException) { e.message ?: "The file cannot be read" } catch (e: SecurityException) { "The file cannot be opened" }
            runOnUiThread { say(answer) }
        }.start()
    }

    private fun askCard(j: Job) = card(Shape.CARD2, R.color.blush) {
        put(heading("Let this device print?", 20f))
        put(text("${j.user} (${j.client}) sent \"${j.name}\".", 16f), 6)
        put(row {
            put(button("Allow") { Thread { hub.allow(j.client) }.start() }, weight = 1f)
            put(button("Don't allow", Kind.QUIET) { Thread { hub.server.refuse(j.client) }.start() }, 10, weight = 1f)
        }, 14)
    }

    /** A test page that is over, and that the person has not said anything about. */
    private fun unjudged(): Job? = hub.server.trial?.job?.takeIf { it.id != hub.judged && (it.state == JobState.FAILED || it.state == JobState.DONE && !hub.settings.hidden("told ${hub.server.trial?.printer?.name}")) }

    private fun judgeCard(j: Job) = card(Shape.CARD2, R.color.sand) {
        fun write(o: phoneprint.Outcome?) { hub.judged = j.id; hub.letter = Letter(hub.server.trial!!, o); show(Place.REPORT) }
        val done = j.state == JobState.DONE
        put(heading(if (done) "How did the test page come out?" else "The test page did not print", 20f))
        put(text(if (done) "Wait until it is out of the printer, then have a look." else "${j.words.trimEnd('.')}. If trying again does not help, a short report helps to solve it.", 15.5f), 6)
        put(row {
            if (done) {
                put(button("It's good") { write(phoneprint.Outcome.GOOD) }, weight = 1f)
                put(button("Not right", Kind.WARM) { write(null) }, 10, weight = 1f)
            } else {
                put(button("Write a report") { write(phoneprint.Outcome.NOTHING) }, weight = 1.3f)
                put(button("Not now", Kind.QUIET) { hub.judged = j.id; home() }, 10, weight = 1f)
            }
        }, 14)
    }

    private fun devicesCard() = card {
        put(heading("Print from your devices", 20f))
        if (hub.server.online) {
            put(text("On the same Wi-Fi, press Print and choose", 15.5f, R.color.soft), 6)
            put(text(hub.server.announcedName, 18f, bold = true), 2)
        } else put(text(hub.networkProblem.ifEmpty { "Connecting to the network" }, 15.5f, R.color.soft), 6)
        put(button("iPhone, Android, Windows, Mac, Linux") { show(Place.DEVICES) }.apply { textSize = 15.5f }, 14)
    }

    private fun jobsCard(jobs: List<Job>) = card(Shape.CARD2) {
        put(row {
            put(heading("Documents", 20f), weight = 1f)
            if (jobs.any { !it.state.finished }) put(small(if (hub.server.queue.paused) "Continue" else "Pause") { hub.server.queue.paused = !hub.server.queue.paused }, 8)
        })
        jobs.take(8).forEach { j ->
            put(row {
                val dot = View(this@MainActivity).apply { background = pebble(tint(when (j.state) { JobState.FAILED, JobState.STOPPED, JobState.HELD -> R.color.clay; JobState.PRINTING, JobState.DONE -> R.color.leaf; else -> R.color.soft }), Shape.CHIP) }
                addView(dot, LinearLayout.LayoutParams(dp(9), dp(11)))
                put(column {
                    put(text(j.name, 16.5f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
                    put(text(j.words, 14.5f, if (j.state == JobState.FAILED || j.state == JobState.STOPPED) R.color.clay else R.color.soft))
                }, 12, weight = 1f)
                if (!j.state.finished) put(small("Cancel") { hub.server.queue.cancel(j, "Cancelled on the phone") }.apply { contentDescription = "Cancel ${j.name}" }, 8)
            }, 12)
        }
    }

    private fun small(label: String, tap: () -> Unit) = button(label, Kind.WARM, tap).apply { textSize = 15f; minHeight = dp(48); setPadding(dp(16), dp(8), dp(16), dp(8)) }

    // ---- Things that keep it from working well ----

    private fun needs(): List<String> = buildList {
        if (!hub.settings.on) return@buildList
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= 23 && !power.isIgnoringBatteryOptimizations(packageName) && !hub.settings.hidden("battery")) add("battery")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !hub.settings.hidden("notices")) add("notices")
        if (!hub.settings.hidden("open") && hub.server.config.access == phoneprint.Access.EVERYONE && hub.server.usable) add("open")
    }

    @SuppressLint("BatteryLife", "InlinedApi")
    private fun needCard(what: String): View {
        val (head, body, yes) = when (what) {
            "battery" -> Triple("Stay awake for printing", "Android puts apps to sleep to save power. Let this one stay awake, or printing may stop when the screen is off.", "Let it stay awake")
            "notices" -> Triple("Hear about paper jams", "Allow notifications, so the phone can tell you when the printer needs paper or someone wants to print.", "Allow notifications")
            else -> Triple("Who may print?", "Right now, anyone on your Wi-Fi can print. That is handy at home. In a shared house or a shop, you can approve each new device first.", "Ask me first")
        }
        return card(Shape.CARD, R.color.sand) {
            put(heading(head, 18.5f)); put(text(body, 15.5f), 6)
            put(row {
                put(button(yes) {
                    when (what) {
                        "battery" -> go(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")), Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        "notices" -> if (Build.VERSION.SDK_INT >= 33 && shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                            else go(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName), Intent(android.provider.Settings.ACTION_SETTINGS))
                        else -> { hub.settings.hide("open"); hub.change { it.copy(access = phoneprint.Access.ASK) } }
                    }
                }, weight = 1.3f)
                put(button(if (what == "open") "It's fine" else "Not now", Kind.QUIET) { hub.settings.hide(what); drawn = ""; home() }, 10, weight = 1f)
            }, 14)
        }
    }

    fun go(vararg i: Intent) { for (x in i) try { startActivity(x); return } catch (e: ActivityNotFoundException) { } catch (e: SecurityException) { } }

    fun open(link: String) = try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) } catch (e: ActivityNotFoundException) { say(link) }
    fun say(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun quietly(block: () -> Unit) = try { block() } catch (e: java.io.IOException) { runOnUiThread { say(e.message ?: "That did not work") } }

    /** Web address for people, preferring the short kind. */
    fun address(): String? = (hub.server.addresses.firstOrNull { it is Inet4Address } ?: hub.server.addresses.firstOrNull())?.let {
        "http://" + (if (it is Inet4Address) it.hostAddress else "[" + it.hostAddress!!.substringBefore('%') + "]") + ":" + hub.server.config.port
    }

    private fun pick() = go(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 2)
    private fun go(i: Intent, code: Int) { @Suppress("DEPRECATION") try { choosing = true; startActivityForResult(i, code) } catch (e: ActivityNotFoundException) { choosing = false; say("This phone has no file picker. Open the document in another app and share it to this one.") } }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (result != RESULT_OK || data == null) return
        if (code == 3) { data.data?.let(::takeFile); return }
        if (code != 2) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        startActivity(ShareActivity.intent(this, uris))
    }
}
