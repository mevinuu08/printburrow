package app.printburrow

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import phoneprint.device.DeviceId
import phoneprint.device.PortStatus
import phoneprint.device.PrinterGoneException
import phoneprint.device.PrinterLink
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** A printer on the USB cable, spoken to as the USB printer class describes. */
class UsbPrinter private constructor(val device: UsbDevice, private val connection: UsbDeviceConnection, private val face: UsbInterface, private val out: UsbEndpoint) : PrinterLink {
    /** Not usable any more. Usually the cable was pulled, but some printers just stop answering. */
    @Volatile var gone = false; private set
    override var id: DeviceId = readId(); private set
    override val port = String.format(java.util.Locale.ROOT, "%04x:%04x", device.vendorId, device.productId)
    /** Asks again, for printers whose answer changes. */
    fun askAgain(): DeviceId { if (!gone) id = readId(); return id }

    private fun readId(): DeviceId {
        val b = ByteArray(1024)
        val n = connection.controlTransfer(0xA1, 0, 0, face.id shl 8 or face.alternateSetting, b, b.size, 5000)
        val id = DeviceId.fromUsb(if (n > 0) b.copyOf(n) else ByteArray(0))
        if (id.model.isNotEmpty()) return id
        // No answer: at least the names from the plug itself, so the person knows which printer we mean.
        fun safe(s: String?) = (s ?: "").replace(';', ' ').replace(':', ' ')
        return DeviceId("MFG:${safe(device.manufacturerName)};MDL:${safe(device.productName).ifEmpty { "USB printer" }};" + id.raw)
    }

    override fun status(): PortStatus? {
        if (gone) return null
        val b = ByteArray(1)
        return if (connection.controlTransfer(0xA1, 1, 0, face.id, b, 1, 1000) == 1) PortStatus.of(b[0].toInt() and 255) else null
    }

    override fun reset() {
        if (!gone) connection.controlTransfer(0x21, 2, 0, face.id, null, 0, 3000)
    }

    /**
     * A printer without paper may take nothing for an hour, so there is no time limit. (Android's simpler bulkTransfer
     * has one, and does not say how much had already been taken when it ran out.)
     */
    @Synchronized
    override fun write(data: ByteArray, length: Int, cancelled: () -> Boolean) {
        val request = UsbRequest()
        if (gone || !request.initialize(connection, out)) { gone = true; throw PrinterGoneException() }
        val waiting = AtomicBoolean(true)
        val watch = Thread({
            try { while (waiting.get()) { Thread.sleep(200); if (waiting.get() && (gone || cancelled())) request.cancel() } } catch (e: InterruptedException) { }
        }, "usb-watch").apply { isDaemon = true; start() }
        try {
            val buffer = ByteBuffer.allocateDirect(PIECE)
            var at = 0
            var refused = 0
            while (at < length) {
                if (cancelled()) return
                if (gone) throw PrinterGoneException()
                val n = minOf(PIECE, length - at)
                buffer.clear(); buffer.put(data, at, n); buffer.flip()
                @Suppress("DEPRECATION")
                val sent = if (request.queue(buffer, n) && connection.requestWait() === request) buffer.position().coerceIn(0, n) else -1
                if (sent > 0) { at += sent; refused = 0; continue }
                if (cancelled()) return
                if (gone) throw PrinterGoneException()
                // The printer said no. Clear its "halt" flag and try again a few times.
                if (++refused > 10) { if (status() == null) { gone = true; throw PrinterGoneException() } else throw IOException("The printer does not accept data") }
                connection.controlTransfer(0x02, 1, 0, out.address, null, 0, 1000)
                Thread.sleep(150)
            }
        } finally {
            waiting.set(false)
            watch.interrupt(); watch.join(500)
            request.close()
        }
    }

    /** Called when Android says the cable was pulled. */
    fun unplugged() { gone = true }

    override fun close() {
        gone = true
        synchronized(this) { connection.releaseInterface(face); connection.close() }
    }

    companion object {
        /** Android before 9 cuts anything longer than this off without saying so. */
        private const val PIECE = 16384

        private fun out(i: UsbInterface): UsbEndpoint? =
            (0 until i.endpointCount).map(i::getEndpoint).firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }

        /** The plain printer connection: two-way if there is one. Protocol 3 is packets, 4 is network printing over USB. */
        private fun face(d: UsbDevice): UsbInterface? = (0 until d.interfaceCount).map(d::getInterface)
            .filter { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER && it.interfaceProtocol in 1..2 && out(it) != null }
            .maxByOrNull { it.interfaceProtocol }

        fun isPrinter(d: UsbDevice) = face(d) != null

        /**
         * Some HP printers first pretend to be a disc with the Windows driver on it ("Smart Install"). HP also makes USB
         * sticks, so this goes by the numbers that those printers have.
         */
        fun isHpDisc(d: UsbDevice) = d.vendorId == 0x03f0 && (d.productId and 255 == 0x2a || d.productName?.contains("LaserJet", true) == true) && disc(d) != null && !isPrinter(d)
        private fun disc(d: UsbDevice) = (0 until d.interfaceCount).map(d::getInterface).firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && out(it) != null }

        /** Asks it to be a printer instead. It then comes back as if plugged in again. The message is the one from usb_modeswitch. */
        fun leaveDiscMode(manager: UsbManager, d: UsbDevice): Boolean {
            val face = disc(d) ?: return false
            val c = try { manager.openDevice(d) } catch (e: RuntimeException) { null } ?: return false
            try {
                if (!c.claimInterface(face, true)) return false
                val message = ByteArray(31)
                "USBC\u0012\u0034\u0056\u0078".forEachIndexed { i, ch -> message[i] = ch.code.toByte() }
                message[14] = 6; message[15] = 0xd0.toByte()
                return c.bulkTransfer(out(face)!!, message, message.size, 3000) == message.size
            } finally { c.releaseInterface(face); c.close() }
        }

        /** Null when Android does not let us, for example because the cable was pulled this moment. */
        fun open(manager: UsbManager, d: UsbDevice): UsbPrinter? {
            val face = face(d) ?: return null
            val c = try { manager.openDevice(d) } catch (e: RuntimeException) { null } ?: return null
            if (!c.claimInterface(face, true)) { c.close(); return null }
            if ((0 until d.interfaceCount).count { d.getInterface(it).id == face.id } > 1) c.setInterface(face)
            return UsbPrinter(d, c, face, out(face)!!)
        }
    }
}
