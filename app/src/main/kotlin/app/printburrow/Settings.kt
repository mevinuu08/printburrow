package app.printburrow

import android.content.Context
import android.os.Build
import phoneprint.Access
import phoneprint.ServerConfig
import phoneprint.driver.Language
import phoneprint.raster.Paper
import java.util.Locale
import java.util.UUID

/** The user's choices, kept on the phone. */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val uuid: String = p.getString("uuid", null) ?: UUID.randomUUID().toString().also { p.edit().putString("uuid", it).apply() }

    /** Whether printing should be on, also after a restart. */
    var on: Boolean
        get() = p.getBoolean("on", true)
        set(v) = p.edit().putBoolean("on", v).apply()

    val named get() = p.contains("name")

    /** Reminders the user has waved away. */
    fun hidden(what: String) = p.getBoolean("hide-$what", false)
    fun hide(what: String) = p.edit().putBoolean("hide-$what", true).apply()

    private val firstName = "Printer on ${Build.MODEL}".take(40)

    fun load() = ServerConfig(
        name = p.getString("name", null) ?: firstName,
        uuid = uuid,
        paper = Paper.find(p.getString("paper", null)) ?: if (Locale.getDefault().country in LETTER) Paper.LETTER else Paper.A4,
        fine = p.getBoolean("fine", false),
        colour = if (p.contains("colour")) p.getBoolean("colour", false) else null,
        duplex = p.getBoolean("duplex", false),
        language = p.getString("language", null)?.let { l -> Language.values().firstOrNull { it.name == l } },
        headDots = p.getInt("dots", 576),
        cut = p.getBoolean("cut", true),
        access = if (p.getBoolean("ask", false)) Access.ASK else Access.EVERYONE,
        allowedClients = p.getStringSet("allowed", null).orEmpty().mapNotNull { val at = it.substringAfter(' ', "").toLongOrNull(); if (at == null) null else it.substringBefore(' ') to at }.toMap(),
        webPrinting = p.getBoolean("web", true),
    )

    fun save(c: ServerConfig) {
        p.edit().apply {
            if (named || c.name != firstName) putString("name", c.name); putString("paper", c.paper.name); putBoolean("fine", c.fine); putBoolean("duplex", c.duplex)
            c.colour.let { if (it == null) remove("colour") else putBoolean("colour", it) }
            putString("language", c.language?.name); putInt("dots", c.headDots); putBoolean("cut", c.cut)
            putBoolean("ask", c.access == Access.ASK); putStringSet("allowed", c.allowedClients.map { (address, at) -> "$address $at" }.toSet()); putBoolean("web", c.webPrinting)
        }.apply()
    }

    private companion object { val LETTER = setOf("US", "CA", "MX", "PH", "CO", "VE", "CL", "GT", "CR", "PA", "DO", "PR", "SV", "HN", "NI") }
}
