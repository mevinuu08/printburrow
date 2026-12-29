package app.printburrow

import phoneprint.device.Support
import phoneprint.job.JobState
import phoneprint.job.PrintQueue

enum class Mood { READY, BUSY, WAITING, TROUBLE, ASLEEP }

/** The one sentence that matters now, for the screen and the notification. */
class Status(val mood: Mood, val title: String, val text: String) {
    companion object {
        fun of(hub: Hub): Status {
            val s = hub.server
            val printer = s.printerId?.name?.ifEmpty { null } ?: "Printer"
            val current = s.queue.current
            val port = s.queue.status
            return when {
                !hub.running || !hub.settings.on -> Status(Mood.ASLEEP, "Printing is off", "Nobody can print until you switch it on.")
                hub.cable == Cable.NO_USB_HOST -> Status(Mood.TROUBLE, "No USB for printers", "This phone says it cannot connect USB devices. Try another old phone.")
                hub.cable == Cable.NEEDS_PERMISSION -> Status(Mood.TROUBLE, "May I use the printer?", "Android asks you once before an app may use ${hub.cableName.ifEmpty { "the printer" }}.")
                hub.cable == Cable.STARTING -> Status(Mood.BUSY, "Waking the printer", "This takes up to half a minute.")
                hub.cable == Cable.NEEDS_FILE -> Status(Mood.TROUBLE, "One file is missing", "The ${hub.cableName} forgets its own software whenever it is switched off. Give this app HP's file once, and it sends it each time.")
                hub.cable == Cable.DISC_MODE -> Status(Mood.TROUBLE, "The printer acts like a disc", "This HP printer is showing its Windows driver disc. Switch off \"Smart Install\" in the printer: the guide says how.")
                hub.cable == Cable.CANNOT_OPEN -> Status(Mood.TROUBLE, "Can't reach the printer", "Unplug the USB cable, wait a moment, and plug it in again.")
                s.printerId == null -> Status(Mood.WAITING, "Plug in the printer", "Use the USB adapter, and switch the printer on.")
                !s.usable -> Status(Mood.TROUBLE, if (s.verdict?.support == Support.UNKNOWN) "Which language?" else "Not supported, sorry", s.verdict?.message ?: "")
                hub.networkProblem.isNotEmpty() -> Status(Mood.TROUBLE, "Not on the network", hub.networkProblem + ".")
                current?.state == JobState.STOPPED -> Status(Mood.TROUBLE, "Waiting for the printer", current.message + ".")
                current != null -> Status(Mood.BUSY, "Printing", "${current.name}: ${current.words.lowercase()}")
                s.queue.paused -> Status(Mood.WAITING, "Paused", "New documents wait until you continue.")
                port != null && !port.ok -> Status(Mood.TROUBLE, "Check the printer", PrintQueue.describe(port))
                else -> Status(Mood.READY, "Ready to print", printer)
            }
        }
    }
}
