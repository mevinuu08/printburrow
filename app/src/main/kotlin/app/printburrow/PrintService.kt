package app.printburrow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import phoneprint.device.StartupFile
import phoneprint.job.JobState
import phoneprint.mdns.Link
import java.io.IOException

/** Keeps the printer on the network while the screen is off, and watches the cable. */
class PrintService : Service() {
    private lateinit var hub: Hub
    private lateinit var usb: UsbManager
    private lateinit var notices: NotificationManager
    /** One thread for the cable and the network, shared by a service that stops and the one that follows it. */
    private val work get() = hub.work
    private var printer: UsbPrinter? = null
    private var links: List<Link> = emptyList()
    private var asked = HashSet<String>()
    /** Discs already asked to become printers. */
    private val awakened = HashSet<String>()
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var shown = ""
    private var warned = ""
    private val redraw: () -> Unit = { notice() }

    override fun onBind(intent: Intent?): IBinder? = null

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        hub = Hub.of(this)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        notices = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        channels()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, build())
        } catch (e: RuntimeException) {
            // Newer Android does not always allow a start from the background. Opening the app starts it again.
            Log.w(Hub.TAG, "foreground refused: $e"); stopSelf(); return
        }
        hub.service = this
        hub.running(true)
        hub.listen(redraw)

        val app = applicationContext
        @Suppress("DEPRECATION")
        (app.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.let { w ->
            wifi = w.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "printburrow:wifi").apply { setReferenceCounted(false); hold { acquire() } }
            // Without this the phone does not hear other devices asking for printers.
            multicast = w.createMulticastLock("printburrow:find").apply { setReferenceCounted(false); hold { acquire() } }
        }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "printburrow:print").apply { setReferenceCounted(false) }

        val system = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED"); addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
        }
        val own = IntentFilter().apply { addAction(PERMISSION); addAction(ALLOW); addAction(REFUSE); addAction(CANCEL) }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(outside, system, RECEIVER_EXPORTED)
            registerReceiver(inside, own, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(outside, system)
            // Older Android cannot keep other apps out here, so only our own certificate may send these.
            registerReceiver(inside, own, "$packageName.OWN", null)
        }
        try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).registerNetworkCallback(NetworkRequest.Builder().build(), networks) } catch (e: RuntimeException) { Log.w(Hub.TAG, "networks: $e") }
        work.post { cable(ask = hub.visible) }
        work.post(round)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { work.post { cable() }; return START_STICKY }

    override fun onDestroy() {
        hub.forget(redraw)
        if (hub.service === this) {
            hub.service = null
            unregisterReceiver(outside); unregisterReceiver(inside)
            try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(networks) } catch (e: RuntimeException) { }
            work.removeCallbacksAndMessages(null)
            work.post {
                hub.server.goOffline()
                lose()
                hold { wake?.release() }; hold { wifi?.release() }; hold { multicast?.release() }
                if (hub.service == null) hub.running(false)
            }
            notices.cancelAll()
        }
        super.onDestroy()
    }

    private fun hold(block: () -> Unit) = try { block() } catch (e: RuntimeException) { Log.w(Hub.TAG, "lock: $e"); Unit }

    // ---- The cable. All on the control thread. ----

    /** Someone is looking at the app: a good moment for Android's question. */
    fun lookAgain() { notices.cancel(2); work.post { asked.clear(); cable(ask = true) } }

    /**
     * [ask]: show Android's permission window if needed. Not when the cable has just been plugged in, because then
     * Android shows its own, better one, which also has "always" for the time after a restart.
     */
    private fun cable(ask: Boolean = false) {
        printer?.let { p -> if (!p.gone && usb.deviceList.values.any { it.deviceName == p.device.deviceName }) return else lose() }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) && usb.deviceList.isEmpty()) return hub.cable(Cable.NO_USB_HOST)
        val devices = usb.deviceList.values
        val d = devices.firstOrNull { UsbPrinter.isPrinter(it) } ?: devices.firstOrNull { UsbPrinter.isHpDisc(it) } ?: return hub.cable(Cable.NOTHING)
        val name = d.productName ?: "USB printer"
        if (!usb.hasPermission(d)) {
            hub.cable(Cable.NEEDS_PERMISSION, name)
            if (ask && asked.add(d.deviceName)) {
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent(PERMISSION).setPackage(packageName), flags or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            return
        }
        if (!UsbPrinter.isPrinter(d)) {
            // Once. It should come back as a printer within seconds; if not, the next look, 20 seconds later, says so.
            if (awakened.add(d.deviceName) && UsbPrinter.leaveDiscMode(usb, d)) return hub.cable(Cable.STARTING, name)
            return hub.cable(Cable.DISC_MODE, name)
        }
        val p = UsbPrinter.open(usb, d) ?: return hub.cable(Cable.CANNOT_OPEN, name)
        printer = p
        hold { wake?.acquire() }
        StartupFile.neededBy(p.id)?.let { if (!startUp(p, it)) { lose(); return hub.cable(Cable.NEEDS_FILE, p.id.name) } }
        // Named after the first printer it meets, unless the person chose a name.
        if (!hub.settings.named && p.id.model.isNotEmpty()) hub.change { it.copy(name = p.id.name.take(40)) }
        hub.server.connect(p)
        hub.cable(Cable.READY, p.id.name)
    }

    /** True when the printer has its software. Takes a while, but until then there is nothing else to do anyway. */
    private fun startUp(p: UsbPrinter, model: String): Boolean {
        val file = hub.startupFile(model) ?: return false
        // Once for each time it is switched on, or when the person looks again.
        if (!asked.add("file for " + p.device.deviceName)) return false
        hub.cable(Cable.STARTING, p.id.name)
        try {
            p.write(file, file.size) { false }
            repeat(40) { Thread.sleep(500); if (StartupFile.neededBy(p.askAgain()) == null) return true }
            Log.w(Hub.TAG, "the printer did not start with its file")
        } catch (e: IOException) { Log.w(Hub.TAG, "start-up file: $e") }
        return false
    }

    private fun lose() {
        val p = printer ?: return
        printer = null
        p.unplugged()
        hub.server.disconnect()
        p.close()
        hold { wake?.release() }
        hub.cable(Cable.NOTHING)
    }

    private val outside = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION") val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    printer?.let { if (it.device.deviceName == d?.deviceName) it.unplugged() }
                    work.post { asked.remove(d?.deviceName); asked.remove("file for " + d?.deviceName); awakened.remove(d?.deviceName); if (printer?.device?.deviceName == d?.deviceName) lose(); cable() }
                }
                // Printers need a moment before they answer.
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> work.postDelayed({ cable() }, 700)
                else -> work.postDelayed(check, 500)
            }
        }
    }

    // ---- The network. Also on the control thread. ----

    private val networks = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { again() }
        override fun onLost(n: Network) { again() }
        override fun onLinkPropertiesChanged(n: Network, p: LinkProperties) { again() }
        private fun again() { work.removeCallbacks(check); work.postDelayed(check, 500) }
    }
    private val check = Runnable { network() }

    /** Now and then we look ourselves, for changes that Android does not report, such as the phone's own hotspot. */
    private val round = object : Runnable { override fun run() { network(); if (printer?.gone != false) cable(); work.postDelayed(this, 20_000) } }

    private fun network() {
        val now = Net.links(this)
        if (hub.server.online && Net.same(now, links)) return
        if (now.isEmpty()) {
            if (hub.server.online) hub.server.goOffline()
            links = now
            return hub.network("This phone is not on Wi-Fi")
        }
        try {
            hub.server.goOnline(now)
            links = now
            hub.network("")
        } catch (e: IOException) {
            Log.w(Hub.TAG, "listen: $e")
            hub.network("Another app on this phone is using the printer's network port (${hub.server.config.port})")
        }
    }

    // ---- Notifications ----

    private val inside = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val client = i.getStringExtra("client")
            when (i.action) {
                PERMISSION -> work.post { cable() }
                ALLOW -> if (client != null) { notices.cancel(client, 3); work.post { hub.allow(client) } }
                REFUSE -> if (client != null) { notices.cancel(client, 3); work.post { hub.server.refuse(client) } }
                CANCEL -> hub.server.queue.current?.let { hub.server.queue.cancel(it, "Cancelled on the phone") }
            }
        }
    }

    /** Android takes two buttons with the same number for one, whatever they carry, so every device gets its own. */
    private val numbers = HashMap<String, Int>()
    private fun number(of: String) = synchronized(numbers) { numbers.getOrPut(of) { numbers.size + 1 } }

    private fun own(action: String, client: String? = null) = PendingIntent.getBroadcast(
        this, number("$action $client"), Intent(action).setPackage(packageName).putExtra("client", client),
        PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0,
    )

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun channels() {
        if (Build.VERSION.SDK_INT < 26) return
        notices.createNotificationChannel(NotificationChannel("on", "Printer is on", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notices.createNotificationChannel(NotificationChannel("help", "Printer needs help", NotificationManager.IMPORTANCE_HIGH))
        notices.createNotificationChannel(NotificationChannel("ask", "Someone wants to print", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun builder(channel: String): Notification.Builder {
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, channel) else Notification.Builder(this).setPriority(if (channel == "on") Notification.PRIORITY_LOW else Notification.PRIORITY_HIGH)
        @Suppress("DEPRECATION")
        return b.setSmallIcon(R.drawable.ic_notice).setColor(getColorOld(R.color.leaf)).setContentIntent(open())
    }

    @Suppress("DEPRECATION") private fun getColorOld(id: Int) = resources.getColor(id)

    private fun build(): Notification {
        val s = Status.of(hub)
        val b = builder("on").setContentTitle(s.title).setContentText(s.text).setOngoing(true).setShowWhen(false)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        @Suppress("DEPRECATION")
        if (hub.server.queue.current != null) b.addAction(0, "Cancel printing", own(CANCEL))
        return b.build()
    }

    private fun notice() {
        val s = Status.of(hub)
        val text = s.title + "|" + s.text + (hub.server.queue.current != null)
        if (text != shown) { shown = text; notices.notify(1, build()) }
        // Out of paper and the like: once, when it starts and only while something is waiting to print.
        val trouble = hub.server.queue.current?.takeIf { it.state == JobState.STOPPED }?.message ?: when (hub.cable) { Cable.NEEDS_PERMISSION -> "Tap to let this app use the printer"; Cable.NEEDS_FILE -> "Tap to give this printer the file it needs"; else -> "" }
        if (trouble != warned && (!hub.visible || trouble.isEmpty())) {
            warned = trouble
            if (trouble.isEmpty()) notices.cancel(2)
            else notices.notify(2, builder("help").setContentTitle(if (hub.cable == Cable.NEEDS_PERMISSION || hub.cable == Cable.NEEDS_FILE) hub.cableName else "The printer needs help").setContentText(trouble).setAutoCancel(true).build())
        }
    }

    fun ask(client: String, user: String) {
        // The address first: the name is only what the device says about itself.
        val who = if (user == "Web page" || user == "Someone") "" else " It calls itself \"${user.take(40)}\"."
        @Suppress("DEPRECATION")
        notices.notify(client, 3, builder("ask").setContentTitle("$client wants to print").setContentText("Allow this device?$who").setAutoCancel(true).setOnlyAlertOnce(true)
            .addAction(0, "Allow", own(ALLOW, client)).addAction(0, "Don't allow", own(REFUSE, client)).build())
    }

    /** Someone pressed "identify" on another device to find out which printer this is. */
    fun identify(message: String) {
        try { RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play() } catch (e: RuntimeException) { }
        notices.notify(4, builder("help").setContentTitle("This is the printer").setContentText(message.ifEmpty { "Another device asked which phone this is" }).setAutoCancel(true).build())
    }

    private companion object {
        const val PERMISSION = "app.printburrow.USB_PERMISSION"
        const val ALLOW = "app.printburrow.ALLOW"
        const val REFUSE = "app.printburrow.REFUSE"
        const val CANCEL = "app.printburrow.CANCEL"
    }
}

/** After a restart or an update. */
class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { Hub.wake(context) }
}
