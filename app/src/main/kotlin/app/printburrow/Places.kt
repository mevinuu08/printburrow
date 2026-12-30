package app.printburrow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.text.InputFilter
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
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
import app.printburrow.ui.row
import app.printburrow.ui.text
import app.printburrow.ui.tint
import app.printburrow.ui.toggle
import phoneprint.Access
import phoneprint.Qr
import phoneprint.device.Support
import phoneprint.driver.Language
import phoneprint.raster.Paper

private fun LinearLayout.steps(vararg s: String) = s.forEachIndexed { i, t ->
    put(context.row {
        gravity = Gravity.TOP
        addView(context.text("${i + 1}", 15f, R.color.ink, bold = true).apply { gravity = Gravity.CENTER; background = context.pebble(context.tint(R.color.sprout), Shape.CHIP) }, LinearLayout.LayoutParams(dp(30), dp(30)))
        put(context.text(t, 16f), 12, weight = 1f)
    }, 10)
}

/** A square code to scan, in whole pixels, at most [room] pixels wide. */
internal fun codePicture(c: Context, s: String, about: String, room: Int): ImageView {
    val m = Qr.encode(s)
    val n = m.size + 8
    val k = maxOf(1, room / n)
    val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
    for (y in 0 until n) for (x in 0 until n) b.setPixel(x, y, if (m.getOrNull(y - 4)?.getOrNull(x - 4) == true) 0xff2b2418.toInt() else Color.WHITE)
    return ImageView(c).apply { setImageBitmap(Bitmap.createScaledBitmap(b, n * k, n * k, false).apply { density = Bitmap.DENSITY_NONE }); scaleType = ImageView.ScaleType.CENTER; contentDescription = about }
}

/** How to print from each kind of device. */
class Devices(private val a: MainActivity) {
    fun fill(c: LinearLayout) = with(a) {
        val name = hub.server.announcedName
        val address = address()
        c.put(text("The device must be on the same Wi-Fi as this phone. There is nothing to install.", 16f, R.color.soft), 14)
        c.put(card {
            put(heading("iPhone and iPad", 20f))
            steps("Open what you want to print and tap Share, then Print.", "Tap Printer and choose \"$name\".", "Tap Print.")
        }, 16)
        c.put(card(Shape.CARD2) {
            put(heading("Android", 20f))
            steps("In the app, open the menu and choose Print (sometimes under Share).", "At the top, choose \"$name\". If it is not there, tap All printers.", "Tap the round print button.")
        }, 12)
        c.put(card {
            put(heading("Windows 10 and 11", 20f))
            steps("Open Settings, Bluetooth & devices (Windows 10: Devices), then Printers & scanners.", "Choose Add device, wait, and add \"$name\".")
            if (address != null) {
                put(text("Not in the list? Choose Add manually, then \"Select a shared printer by name\", and type:", 15.5f, R.color.soft), 12)
                put(copyable("$address/ipp/print"), 8)
            }
        }, 12)
        c.put(card(Shape.CARD2) {
            put(heading("Mac", 20f))
            steps("Open System Settings, then Printers & Scanners.", "Choose Add Printer and pick \"$name\".")
        }, 12)
        c.put(card {
            put(heading("Linux and Chromebook", 20f))
            put(text("It appears by itself in the print window. If not, add a printer in the settings and pick \"$name\".", 16f), 8)
        }, 12)
        if (address != null && hub.server.config.webPrinting) c.put(card(Shape.CARD2, R.color.sprout) {
            put(heading("Anything else with a browser", 20f))
            put(text("Scan this, or type the address, and choose a PDF or a photo to print.", 16f), 8)
            addView(codePicture(a, address, "Square code with the address $address", dp(180)), LinearLayout.LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(14) })
            put(copyable(address), 12)
        }, 12)
    }

    private fun copyable(s: String) = a.text(s, 16f, bold = true).apply { setTextIsSelectable(true); background = context.pebble(context.tint(R.color.sand), Shape.CHIP); setPadding(dp(14), dp(11), dp(14), dp(11)) }
}

class Choices(private val a: MainActivity) {
    fun fill(c: LinearLayout) = with(a) {
        val now = hub.server.config
        val able = hub.server.abilities()
        val language = hub.server.language

        c.put(card {
            put(heading("Name", 20f))
            put(text("What people see when they choose a printer.", 15f, R.color.soft), 4)
            val field = put(EditText(a).apply {
                setText(now.name); textSize = 17f; setTextColor(tint(R.color.ink)); setSingleLine(); imeOptions = EditorInfo.IME_ACTION_DONE
                filters = arrayOf(InputFilter.LengthFilter(40)); contentDescription = "Name of the printer"; minHeight = dp(52)
                background = pebble(tint(R.color.sand), Shape.CHIP); setPadding(dp(14), dp(10), dp(14), dp(10))
            }, 10)
            fun save() { val n = field.text.toString().trim(); if (n.isNotEmpty() && n != hub.server.config.name) hub.change { it.copy(name = n) } }
            field.setOnFocusChangeListener { _, on -> if (!on) save() }
            field.setOnEditorActionListener { v, _, _ -> save(); v.clearFocus(); (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); true }
        }, 14)

        c.put(card(Shape.CARD2) {
            put(heading("Paper and quality", 20f))
            if (language != Language.ESCPOS) {
                put(text("Paper in the printer", 15f, R.color.soft), 10)
                put(choice(Paper.SHEETS.map { it to it.label }, now.paper) { p -> hub.change { it.copy(paper = p) } }, 6)
                if (language == null || language.dpis.size > 1 || language == Language.ESCPR) {
                    put(text("Quality", 15f, R.color.soft), 14)
                    put(choice(listOf(false to "Fast", true to "Fine"), now.fine) { f -> hub.change { it.copy(fine = f) } }, 6)
                }
                if (language?.duplex != false) put(toggle("Can print on both sides", "Only switch this on if the printer turns the paper itself", now.duplex) { d -> hub.change { it.copy(duplex = d) } }, 10)
                if (language?.colour == true) put(toggle("Colour printer", null, able.colour) { v -> hub.change { it.copy(colour = v) } }, 6)
            } else {
                put(text("Width of the roll", 15f, R.color.soft), 10)
                put(choice(listOf(576 to "80 mm", 384 to "58 mm"), now.headDots) { d -> hub.change { it.copy(headDots = d) } }, 6)
                put(toggle("Cut the paper after printing", null, now.cut) { v -> hub.change { it.copy(cut = v) } }, 10)
            }
        }, 12)

        c.put(card {
            put(heading("Who may print", 20f))
            put(text("Only devices on your own Wi-Fi can reach this printer, never the internet.", 15f, R.color.soft), 4)
            put(toggle("Ask me about new devices", "Their first document waits until you allow it. A device is known by its network address, so after a month without printing it has to ask again.", now.access == Access.ASK) { v -> hub.change { it.copy(access = if (v) Access.ASK else Access.EVERYONE) } }, 8)
            put(toggle("Printing from a web browser", "For devices that have no print button", now.webPrinting) { v -> hub.change { it.copy(webPrinting = v) } }, 6)
            if (now.allowedClients.isNotEmpty()) put(button("Forget ${now.allowedClients.size} allowed " + if (now.allowedClients.size == 1) "device" else "devices", Kind.WARM) { hub.change { it.copy(allowedClients = emptyMap()) }; say("Forgotten"); show(Place.SETTINGS) }, 10)
        }, 12)

        c.put(card(Shape.CARD2) {
            put(heading("Printer language", 20f))
            val v = hub.server.verdict
            put(text(v?.message ?: "When a printer is plugged in, the app asks it which language it understands.", 15f, R.color.soft), 4)
            put(choice(listOf<Pair<Language?, String>>(null to "Automatic") + Language.values().map { it to it.label }, now.language) { l -> hub.change { it.copy(language = l) } }, 10)
            put(text(if (v?.support == Support.NO) "The wrong language makes a printer print pages of strange signs. If that happens, switch the printer off." else "Change this only if the test page does not come out right.", 14.5f, if (v?.support == Support.NO) R.color.clay else R.color.soft), 10)
            hub.server.printerId?.let { put(text("The printer says: ${it.raw.take(300)}", 13f, R.color.soft).apply { setTextIsSelectable(true) }, 10) }
        }, 12)
    }
}

class Guide(private val a: MainActivity) {
    fun fill(c: LinearLayout) = with(a) {
        c.put(card {
            put(heading("Connecting the printer", 20f))
            steps(
                "Buy a \"USB OTG adapter\" that fits this phone: Micro-USB or USB-C on one side, a normal USB socket on the other.",
                "Plug the printer's own USB cable into the adapter, and the adapter into the phone. Switch the printer on.",
                "When Android asks, tick \"always\" and allow it. Then the printer also works by itself after a restart.",
                "Print the test page.",
            )
        }, 14)
        c.put(card(Shape.CARD, R.color.sprout) {
            put(heading("Did it work with your printer?", 20f))
            put(text("Good or bad, a short report helps everyone with the same printer or phone. The app writes it, and you see every word first.", 16f), 8)
            put(button("How did it go?") { hub.letter = Letter(hub.server.trial?.takeIf { hub.server.printerId == null || it.printer?.raw == hub.server.printerId?.raw } ?: hub.server.now(), null); show(Place.REPORT) }, 14)
        }, 12)
        c.put(card(Shape.CARD2, R.color.sand) {
            put(heading("Keeping the phone charged", 20f))
            put(text("Many old phones cannot charge while a USB device is plugged in. Then the battery lasts a day or less. Look for an \"OTG adapter with power\" or \"OTG Y-cable\", and try it: it works on some phones and not on others.", 16f), 8)
        }, 12)
        c.put(card {
            put(heading("After a restart", 20f))
            put(text("Printing starts by itself. On some phones it waits until the phone has been unlocked once, so a phone used only for printing is best without a screen lock.", 16f), 8)
        }, 12)
        c.put(card(Shape.CARD2) {
            put(heading("If something is wrong", 20f))
            for ((q, answer) in listOf(
                "The printer is not in the list" to "Both devices must be on the same Wi-Fi. Guest networks, and some routers with \"AP isolation\", keep devices apart. A VPN on the other device can hide it too.",
                "The phone does not see the printer" to "Try another adapter: some only charge. Some phones have \"OTG connection\" in their settings, which must be on. Not every phone can do this.",
                "Strange signs come out" to "The printer understands another language. Switch it off, then choose another one in Settings, or \"Automatic\".",
                "An HP printer acts like a disc" to "Some HP printers show a disc with Windows software first. The app asks them to stop that. If yours does not listen, switch off \"HP Smart Install\" in the printer's own menu, or with HP's tool on a computer.",
                "Printing stops when the screen is off" to "Let the app stay awake: Android settings, Apps, Printburrow, Battery, Unrestricted. Some makers have an extra list of apps that may start by themselves.",
            )) { put(text(q, 16.5f, bold = true), 12); put(text(answer, 15.5f, R.color.soft), 2) }
        }, 12)
        c.put(card {
            put(heading("Your documents", 20f))
            put(text("Documents go straight from your device to this phone and the printer. They are deleted when printed. There is no account, no advertising, and the app sends nothing to the internet. Only you can, if you post a report about your printer. On the way over your Wi-Fi they are not encrypted, so use a Wi-Fi you trust.", 16f), 8)
        }, 12)
        c.put(card(Shape.CARD2) {
            put(heading("About", 20f))
            put(text("Printburrow ${BuildConfig.VERSION_NAME}. Free software under the GNU General Public License, version 3 or later, without any warranty. The part for Brother printers is based on brlaser by Peter De Wachter, the part for small HP lasers on foo2zjs by Rick Richardson and JBIG-KIT by Markus Kuhn, and the part for Epson inkjets on Epson's own free driver. Not connected with any printer maker.", 15.5f), 8)
        }, 12)
    }
}
