package phoneprint.device

import java.io.Closeable
import java.io.IOException

/** The one-byte status every USB printer can give (USB printer class, GET_PORT_STATUS). */
data class PortStatus(val paperOut: Boolean, val online: Boolean, val error: Boolean) {
    val ok get() = !paperOut && online && !error

    companion object {
        fun of(b: Int) = PortStatus(paperOut = b and 0x20 != 0, online = b and 0x10 != 0, error = b and 0x08 == 0)
    }
}

class PrinterGoneException(message: String = "The printer was unplugged") : IOException(message)

/** A cable to a printer. The Android app has the USB one; tests use a pretend one. */
interface PrinterLink : Closeable {
    val id: DeviceId
    /** The numbers of the maker and the model on the cable, such as "03f0:2b17". */
    val port: String get() = ""

    /**
     * Sends everything, waiting as long as the printer needs, for example while it has no paper.
     * Returns early when [cancelled] becomes true. Throws [PrinterGoneException] when unplugged.
     */
    fun write(data: ByteArray, length: Int, cancelled: () -> Boolean)

    /** Null when the printer does not answer. May be called while [write] is waiting in another thread. */
    fun status(): PortStatus?

    /** Makes the printer forget a half-sent job. Best effort. */
    fun reset() {}
}
