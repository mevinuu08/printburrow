package phoneprint

import phoneprint.device.DeviceId
import phoneprint.device.Identify
import phoneprint.device.PrinterLink
import phoneprint.device.Support
import phoneprint.device.Verdict
import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.http.HttpServer
import phoneprint.http.Request
import phoneprint.http.Response
import phoneprint.ipp.Abilities
import phoneprint.ipp.Attr
import phoneprint.ipp.Description
import phoneprint.ipp.Formats
import phoneprint.ipp.IppService
import phoneprint.ipp.Origin
import phoneprint.ipp.PrinterState
import phoneprint.job.Connected
import phoneprint.job.Job
import phoneprint.job.JobOptions
import phoneprint.job.PrintQueue
import phoneprint.job.RefusedException
import phoneprint.job.Renderer
import phoneprint.mdns.Link
import phoneprint.mdns.Responder
import phoneprint.raster.Paper
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress

/** Everything together: the queue, the network printer and its announcement. The Android app and the test program both use this. */
class PrintServer(
    spool: File,
    renderer: Renderer,
    config: ServerConfig,
    private val hostLabel: String,
    private val events: Events,
    private val asset: (String) -> ByteArray? = { null },
) {
    interface Events {
        /** Something visible changed: a job, the printer, or an error. Called from any thread, and often. */
        fun changed() {}
        fun askPermission(client: String, user: String) {}
        fun identify(message: String) {}
        fun log(text: String) {}
        /** The server itself changed its settings, and they should be remembered. */
        fun remember(config: ServerConfig) {}
    }

    private val startedAt = System.currentTimeMillis()
    @Volatile private var links: List<Link> = emptyList()
    @Volatile private var configChangedAt = startedAt
    @Volatile private var stateChangedAt = startedAt
    @Volatile private var lastState = ""
    @Volatile var config: ServerConfig = config; private set
    @Volatile var verdict: Verdict? = null; private set
    @Volatile var printerId: DeviceId? = null; private set
    /** The latest test page, and what it was printed with. */
    @Volatile var trial: Trial? = null; private set
    @Volatile private var port = ""
    /** Why there is no printer, if there is more to say than that it is not plugged in. */
    @Volatile var absent = ""
    @Volatile var announcedName: String = config.name; private set
    private var http: HttpServer? = null
    private var mdns: Responder? = null

    val queue = PrintQueue(spool, renderer, { this.config.maxMegabytes * 1024L * 1024 }, events::changed, events::log)
    private val web = WebPages(this, asset)

    val online get() = http != null
    val addresses: List<InetAddress> get() = links.flatMap { it.addresses }.filter { !it.isLinkLocalAddress }
    val language: Language? get() = config.language ?: verdict?.language
    val usable: Boolean get() = printerId != null && language != null

    // ---- The printer on the cable ----

    fun connect(link: PrinterLink) {
        val id = link.id
        port = link.port
        printerId = id
        verdict = Identify.check(id)
        configChanged()
        queue.connect(Connected(link, ::setup))
    }

    fun disconnect() {
        printerId = null
        port = ""
        verdict = null
        queue.connect(null)
        configChanged()
    }

    private fun setup(o: JobOptions): PrintSetup? {
        val a = abilities()
        val language = a.language ?: return null
        return PrintSetup(
            language, a.paper, a.dpi, colour = a.colour && o.colour, duplex = a.duplex && o.duplex, duplexShortEdge = o.duplexShortEdge,
            pjl = verdict?.pjl == true, model = printerId?.model ?: "", cut = config.cut, headDots = config.headDots, fine = config.fine,
        )
    }

    fun abilities(): Abilities {
        val c = config
        val l = language
        val receipt = l == Language.ESCPOS
        val paper = if (receipt) (if (c.headDots <= 420) Paper.ROLL_58 else Paper.ROLL_80) else if (c.paper in Paper.SHEETS) c.paper else Paper.A4
        return Abilities(
            makeAndModel = printerId?.name?.ifEmpty { null } ?: "USB printer",
            language = l,
            // Clients may send any of these sizes: the page is fitted to the paper that is loaded.
            papers = listOf(paper) + (if (receipt) listOf(Paper.A4, Paper.LETTER) else Paper.SHEETS).filter { it != paper },
            paper = paper,
            dpi = if (l == null) 300 else if (c.fine) l.dpis.last() else l.dpis.first(),
            colour = l?.colour == true && (c.colour ?: (verdict?.colour == true)),
            duplex = c.duplex && l?.duplex != false,
        )
    }

    // ---- Settings ----

    fun update(new: ServerConfig) {
        val old = config
        config = new
        configChanged()
        if (online && old.port != new.port) { val l = links; goOffline(); goOnline(l) }
        // A new name needs only a new announcement. Documents that are arriving are not disturbed.
        else if (online && old.name != new.name) synchronized(this) { mdns?.stop(); http?.let { mdns = announce(it) } }
        events.changed()
    }

    private fun announce(server: HttpServer) = Responder({ links }, hostLabel, server.boundPort, config.name, ::txt, { announcedName = it; events.changed() }, events::log, ::isLocal).also { it.start() }

    fun allow(client: String) {
        refused.remove(client)
        config = config.copy(allowedClients = config.allowedClients + (client to System.currentTimeMillis()))
        queue.release(client)
    }

    /** For a while it cannot even ask again. */
    fun refuse(client: String) {
        if (refused.size > 200) refused.clear()
        refused[client] = System.currentTimeMillis()
        queue.list().filter { it.client == client && !it.state.finished }.forEach { queue.cancel(it, "Not allowed by the owner") }
    }
    private val refused = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun configChanged() { configChangedAt = System.currentTimeMillis(); mdns?.refresh() }

    // ---- The network ----

    @Synchronized
    fun goOnline(on: List<Link>) {
        // Another address or another Wi-Fi: only the announcement changes. Documents that are arriving are not disturbed.
        http?.takeIf { it.boundPort == config.port }?.let { links = on; mdns?.stop(); mdns = announce(it); return events.changed() }
        if (http != null) goOffline()
        links = on
        val server = HttpServer(config.port, { client, _ -> isLocal(client) }, ::serve, events::log)
        server.start()
        http = server
        mdns = announce(server)
        events.changed()
    }

    @Synchronized
    fun goOffline() {
        mdns?.stop(); mdns = null
        http?.stop(); http = null
        links = emptyList()
        events.changed()
    }

    fun close() { goOffline(); queue.close() }

    /** Only devices on the same network as us: never from the internet, even when the phone has a public address. */
    private fun isLocal(client: InetAddress): Boolean {
        if (client.isLoopbackAddress) return true
        return links.any { link ->
            link.nic.interfaceAddresses.any { a ->
                val own = a.address
                own.address.size == client.address.size && link.addresses.any { it.address.contentEquals(own.address) } && samePrefix(own.address, client.address, a.networkPrefixLength.toInt())
            } || client is Inet6Address && client.isLinkLocalAddress && (client.scopeId == 0 || client.scopeId == link.nic.index)
        }
    }

    private fun samePrefix(a: ByteArray, b: ByteArray, bits: Int): Boolean {
        for (i in 0 until bits.coerceIn(8, a.size * 8)) {
            val m = 0x80 ushr (i % 8)
            if (a[i / 8].toInt() and m != b[i / 8].toInt() and m) return false
        }
        return true
    }

    private fun txt(): List<Pair<String, String>> {
        val a = abilities()
        return listOf(
            "txtvers" to "1", "qtotal" to "1", "rp" to "ipp/print", "ty" to a.makeAndModel, "product" to "(${a.makeAndModel})", "note" to "",
            "adminurl" to "http://${mdns?.hostName ?: "$hostLabel.local"}:${http?.boundPort ?: config.port}/", "pdl" to Formats.PDL.joinToString(","),
            "URF" to a.urf.joinToString(","), "UUID" to config.uuid, "priority" to "50", "Color" to if (a.colour) "T" else "F", "Duplex" to if (a.duplex) "T" else "F",
            "Copies" to "T", "Scan" to "F", "Fax" to "F", "kind" to if (a.receipt) "receipt" else "document,photo", "PaperMax" to "legal-A4",
        )
    }

    private val ipp = IppService(queue, object : IppService.Host {
        override fun attributes(origin: Origin): List<Attr> =
            Description.attributes(config.name, announcedName, config.uuid, "", abilities(), origin, state(), config.maxMegabytes * 1024)
        override fun accepting() = printerId == null || usable
        override fun mustAsk(client: String) = this@PrintServer.mustAsk(client)
        override fun ask(client: String, user: String) = events.askPermission(client, user)
        private var last = 0L
        override fun identify(message: String) {
            val now = System.nanoTime()
            synchronized(this) { if (last != 0L && now - last < 10_000_000_000L) return; last = now }
            events.identify(message)
        }
        override fun upTime() = seconds(System.currentTimeMillis())
        override fun upTimeOf(millis: Long) = seconds(millis)
    })

    /**
     * Whether someone has to allow this device first. A device is known by its address, which a router may give to
     * another device later, so an address that is not used for a month has to ask again.
     */
    internal fun mustAsk(client: String): Boolean {
        val now = System.currentTimeMillis()
        if (config.access != Access.ASK || InetAddress.getByName(client).isLoopbackAddress) return false
        val last = config.allowedClients[client]
        if (last != null && now - last < FORGET_MS) {
            if (now - last > DAY_MS) { config = config.copy(allowedClients = config.allowedClients + (client to now)); events.remember(config) }
            return false
        }
        if (now - (refused[client] ?: 0L) < REFUSED_MS) throw RefusedException(false, "The owner of the printer did not allow this device")
        return true
    }
    internal fun ask(client: String, user: String) = events.askPermission(client, user)

    private fun seconds(millis: Long) = ((millis - startedAt) / 1000).toInt() + 1

    internal fun state(): PrinterState {
        val open = queue.list().filter { !it.state.finished }
        val s = queue.status
        val reasons = ArrayList<String>()
        if (printerId == null) reasons += "offline-report"
        else if (!usable) reasons += "other-error"
        if (queue.paused) reasons += "paused"
        if (s != null) {
            if (s.paperOut) reasons += "media-empty-error"
            else if (s.error) reasons += "other-warning"
            else if (!s.online) reasons += "offline-report"
        }
        val stopped = printerId == null || !usable || queue.paused || s?.paperOut == true
        val code = if (stopped) 5 else if (queue.current != null) 4 else 3
        val message = when {
            printerId == null -> absent.ifEmpty { "The printer is not plugged in" } + ". Documents wait until it is ready."
            !usable -> verdict?.message ?: ""
            queue.paused -> "Paused on the phone"
            s != null && !s.ok -> PrintQueue.describe(s)
            code == 4 -> "Printing"
            else -> "Ready"
        }
        val key = "$code $reasons"
        if (key != lastState) { lastState = key; stateChangedAt = System.currentTimeMillis() }
        val now = System.currentTimeMillis()
        return PrinterState(code, reasons.ifEmpty { listOf("none") }.distinct(), message, printerId == null || usable, open.size, seconds(now), seconds(stateChangedAt), seconds(configChangedAt))
    }

    private fun serve(r: Request): Response {
        // A web page on the internet must not be able to print or look around by pretending to be us (DNS rebinding).
        if (!plausibleHost(r.host)) return Response.text(403, "Unknown host name")
        val client = clientName(r.client)
        if (r.method == "POST" && r.header("content-type")?.substringBefore(';')?.trim()?.lowercase() == "application/ipp") {
            if (r.header("origin") != null) return Response.text(403, "Not allowed from a web page")
            val origin = Origin(r.host.ifEmpty { r.local.hostAddress!!.substringBefore('%') }, r.port)
            return Response(200, "application/ipp", ipp.handle(r.body, client, origin).encode())
        }
        return web.serve(r, client)
    }

    private fun plausibleHost(h: String): Boolean {
        val name = h.trimEnd('.').lowercase()
        return name.isEmpty() || '.' !in name || LOCAL_NAMES.any { name.endsWith(it) } || name.all { it.isDigit() || it == '.' } || ':' in name
    }

    /** Submits a document from this phone itself, or from the web page. */
    fun submit(name: String, user: String, client: String, options: JobOptions, input: InputStream, begun: (Job) -> Unit = {}) {
        val held = mustAsk(client)
        val job = queue.create(name, user, client, options, held)
        begun(job)
        if (held) ask(client, user)
        queue.receive(job, input)
    }

    fun printTestPage() {
        val a = abilities()
        submit("Test page", "This phone", "127.0.0.1", JobOptions(), TestPage.pdf(a.makeAndModel, a.language?.label ?: "", a.paper, a.dpi, a.colour).inputStream()) { trial = now(it) }
    }

    /** The printer and the settings as they are now, for a report. */
    fun now(testPage: Job? = null): Trial = abilities().let { Trial(testPage, printerId, port, it.language, config.language != null, it.dpi, it.paper, it.colour) }

    companion object {
        private const val DAY_MS = 24 * 3600_000L
        private const val FORGET_MS = 30 * DAY_MS
        private const val REFUSED_MS = 15 * 60_000L
        private val LOCAL_NAMES = listOf(".local", ".lan", ".home", ".home.arpa", ".localdomain", ".internal", ".intranet", ".private", ".corp", ".fritz.box")
        fun clientName(a: InetAddress): String = a.hostAddress!!.substringBefore('%')
    }
}
