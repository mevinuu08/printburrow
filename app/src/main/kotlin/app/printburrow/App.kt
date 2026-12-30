package app.printburrow

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import phoneprint.PrintServer
import phoneprint.device.StartupFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

class App : Application()

/** What is wrong with the cable, or nothing. */
enum class Cable { NOTHING, READY, NEEDS_PERMISSION, STARTING, NEEDS_FILE, DISC_MODE, CANNOT_OPEN, NO_USB_HOST }

/** The one print server of this app, shared by the service and the screens. */
class Hub private constructor(context: Context) {
    /** Storage that can be read before the phone is unlocked, so that printing works right after a restart. */
    val context: Context = context.applicationContext.let { if (Build.VERSION.SDK_INT >= 24) it.createDeviceProtectedStorageContext() else it }
    val settings = Settings(this.context)
    val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private var told = false

    @Volatile var cable = Cable.NOTHING; private set
    @Volatile var cableName = ""; private set
    /** Why the printer cannot be reached from the network, or empty. */
    @Volatile var networkProblem = ""; private set
    @Volatile var running = false; private set
    /** The main window is on screen, so there is no need for a notification about what it already shows. */
    @Volatile var visible = false
    @Volatile var service: PrintService? = null
    /** What the person is writing about a printer. Kept while the screen turns. */
    var letter: Letter? = null
    /** The last test page that the person has said something about, or does not want to. */
    var judged = 0
    val work = Handler(HandlerThread("control").apply { start() }.looper)

    val server = PrintServer(
        File(this.context.noBackupFilesDir, "waiting"), SafeRenderer(this.context), settings.load(), "printburrow-" + settings.uuid.take(4),
        object : PrintServer.Events {
            override fun changed() = this@Hub.changed()
            override fun askPermission(client: String, user: String) { main.post { service?.ask(client, user) } }
            override fun identify(message: String) { main.post { service?.identify(message) } }
            override fun log(text: String) { Log.i(TAG, text) }
            override fun remember(config: phoneprint.ServerConfig) = settings.save(config)
        },
        ::icon,
    )

    /** Calls everybody who shows something, on the main thread, and not more than about ten times a second. */
    fun changed() {
        synchronized(listeners) { if (told) return; told = true }
        main.postDelayed({ synchronized(listeners) { told = false }; listeners.forEach { it() } }, 100)
    }
    fun listen(l: () -> Unit) { listeners += l }
    fun forget(l: () -> Unit) { listeners -= l }

    fun cable(c: Cable, name: String = "") { if (c != cable || name != cableName) {
        cable = c; cableName = name
        server.absent = when (c) {
            Cable.NEEDS_PERMISSION -> "Someone has to allow the printer on the phone's screen"
            Cable.STARTING -> "The printer is waking up"
            Cable.NEEDS_FILE -> "The printer needs a file: look at the phone's screen"
            Cable.DISC_MODE -> "The printer acts like a disc: look at the phone's screen"
            Cable.CANNOT_OPEN -> "The phone cannot reach the printer"
            else -> ""
        }
        changed()
    } }
    fun network(problem: String) { if (problem != networkProblem) { networkProblem = problem; changed() } }
    fun running(on: Boolean) { running = on; changed() }

    /** Changes the settings, remembers them and tells the server. Not on the main thread: it may touch the network. */
    fun change(edit: (phoneprint.ServerConfig) -> phoneprint.ServerConfig) = Thread {
        synchronized(settings) {
            val c = edit(server.config)
            settings.save(c)
            try { server.update(c) } catch (e: java.io.IOException) { network("The network port is busy") }
        }
    }.start()

    // ---- The start-up file that some HP lasers need every time they are switched on. ----

    private fun startup(model: String) = File(context.noBackupFilesDir, "startup-$model")
    fun startupFile(model: String): ByteArray? = startup(model).let { if (it.isFile) it.readBytes() else null }

    /** Takes what [model] needs from the file that the person chose. Throws an IOException that says what is wrong. */
    fun startupFile(model: String, chosen: java.io.InputStream, name: String) {
        val b = StartupFile.find(chosen, name, model)
        val new = File(context.noBackupFilesDir, "startup.new")
        new.writeBytes(b)
        if (!new.renameTo(startup(model))) throw java.io.IOException("This phone's storage is full")
        service?.lookAgain()
    }

    fun allow(client: String) = synchronized(settings) { server.allow(client); settings.save(server.config); changed() }

    private fun icon(name: String): ByteArray? {
        val size = Regex("icon-(48|128|512)\\.png").matchEntire(name)?.groupValues?.get(1)?.toInt() ?: return null
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val d = context.getDrawable(R.drawable.ic_logo) ?: return null
        d.setBounds(0, 0, size, size); d.draw(Canvas(bitmap))
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); bitmap.recycle() }.toByteArray()
    }

    companion object {
        const val TAG = "Printburrow"
        @Volatile private var hub: Hub? = null
        fun of(context: Context): Hub = hub ?: synchronized(this) { hub ?: Hub(context).also { hub = it } }

        /** Starts or stops the service, following the user's on/off choice. */
        fun wake(context: Context) {
            val i = Intent(context, PrintService::class.java)
            try {
                if (!of(context).settings.on) context.stopService(i)
                else if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            } catch (e: RuntimeException) { Log.w(TAG, "cannot start now: $e") }
        }
    }
}
