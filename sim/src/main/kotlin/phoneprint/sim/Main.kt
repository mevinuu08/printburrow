package phoneprint.sim

import phoneprint.Access
import phoneprint.PrintServer
import phoneprint.ServerConfig
import phoneprint.device.DeviceId
import phoneprint.device.PortStatus
import phoneprint.device.PrinterGoneException
import phoneprint.device.PrinterLink
import phoneprint.driver.Language
import phoneprint.mdns.Link
import phoneprint.raster.Paper
import java.io.File
import java.io.FileOutputStream
import java.net.NetworkInterface

/** A pretend printer: keeps what it is sent in a file, and has a paper tray and a cable that can be "removed". */
class FakePrinter(override val id: DeviceId, private val dir: File, private val bytesPerSecond: Long = Long.MAX_VALUE) : PrinterLink {
    @Volatile var paper = true
    @Volatile var plugged = true
    @Volatile var resets = 0
    @Volatile var received = 0L
    private var out = FileOutputStream(File(dir, "printer.bin"))

    override fun write(data: ByteArray, length: Int, cancelled: () -> Boolean) {
        var at = 0
        while (at < length) {
            while (!paper && plugged && !cancelled()) Thread.sleep(20)
            if (!plugged) throw PrinterGoneException()
            if (cancelled()) return
            val n = minOf(4096, length - at)
            out.write(data, at, n); out.flush()
            at += n; received += n
            if (bytesPerSecond < Long.MAX_VALUE) Thread.sleep(n * 1000L / bytesPerSecond)
        }
    }

    override fun status() = if (plugged) PortStatus(!paper, true, !paper) else null
    override fun reset() { resets++ }
    override fun close() = out.close()
}

/**
 * Runs the server on this computer. Commands on standard input: paper off/on, unplug, plug, quit.
 *
 * --out DIR --id "MFG:..;" --port N --paper A4|Letter --language PCL5 --colour --duplex --fine --ask --nic eth0 --slow BYTES
 */
fun main(args: Array<String>) {
    fun arg(n: String) = args.indexOf("--$n").let { if (it >= 0) args.getOrNull(it + 1) else null }
    fun flag(n: String) = "--$n" in args
    val dir = File(arg("out") ?: "out").apply { mkdirs() }
    val id = DeviceId(arg("id") ?: "MFG:Simulated;MDL:LaserPrinter 4;CMD:PJL,PCL,PCLXL,POSTSCRIPT;")
    val config = ServerConfig(
        name = arg("name") ?: "Pretend Printer", uuid = arg("uuid") ?: "0f6a2c1e-7a54-4b7e-9d3c-5d1f0c2b8a01", port = arg("port")?.toInt() ?: 8631,
        paper = Paper.SHEETS.firstOrNull { it.label.equals(arg("paper"), true) } ?: Paper.A4, fine = flag("fine"), colour = if (flag("colour")) true else null,
        duplex = flag("duplex"), language = arg("language")?.let { Language.valueOf(it) }, access = if (flag("ask")) Access.ASK else Access.EVERYONE,
        maxMegabytes = arg("max")?.toInt() ?: 200, headDots = arg("dots")?.toInt() ?: 576,
    )
    lateinit var server: PrintServer
    server = PrintServer(File(dir, "spool"), PcRenderer(), config, arg("host") ?: "pretend-printer", object : PrintServer.Events {
        override fun askPermission(client: String, user: String) = println("ASK $client $user")
        override fun identify(message: String) = println("IDENTIFY $message")
        override fun log(text: String) = println("LOG $text")
    })
    val nic = arg("nic") ?: "lo"
    val net = NetworkInterface.getByName(nic)
    fun plug() = FakePrinter(id, dir, arg("slow")?.toLong() ?: Long.MAX_VALUE).also { server.connect(it) }
    var printer = plug()
    println("PRINTER ${server.verdict}")
    server.goOnline(listOf(Link(net, net.inetAddresses.toList())))
    println("READY ${config.port}")
    for (line in generateSequence(::readLine)) when (line.trim()) {
        "paper off" -> printer.paper = false
        "paper on" -> printer.paper = true
        "unplug" -> { printer.plugged = false; server.disconnect() }
        "plug" -> printer = plug()
        "allow" -> server.queue.list().forEach { server.allow(it.client) }
        "test" -> server.printTestPage()
        "jobs" -> server.queue.list().forEach { println("JOB ${it.id} ${it.state} pages=${it.pagesDone} ${it.name}: ${it.message}") }
        "quit" -> { server.close(); return }
    }
    Thread.sleep(Long.MAX_VALUE)
}
