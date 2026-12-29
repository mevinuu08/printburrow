package phoneprint

import phoneprint.driver.Language
import phoneprint.raster.Paper

/** Who may print. */
enum class Access { EVERYONE, ASK }

/** The user's choices. An immutable snapshot, so every part sees the same thing. */
data class ServerConfig(
    /** The name people see in their print dialog. */
    val name: String,
    val uuid: String,
    val port: Int = 8631,
    val paper: Paper = Paper.A4,
    /** 600 dots per inch instead of 300, for printers that have both. */
    val fine: Boolean = false,
    /** Null: follow what the printer says. */
    val colour: Boolean? = null,
    val duplex: Boolean = false,
    /** Null: choose from what the printer says. */
    val language: Language? = null,
    /** Receipt printers: 576 dots for 80 mm paper, 384 for 58 mm. */
    val headDots: Int = 576,
    val cut: Boolean = true,
    val access: Access = Access.EVERYONE,
    /** Address of each allowed device, and when it last printed. */
    val allowedClients: Map<String, Long> = emptyMap(),
    val webPrinting: Boolean = true,
    val maxMegabytes: Int = 200,
)
