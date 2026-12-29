package phoneprint.ipp

import phoneprint.driver.Language
import phoneprint.driver.PrintSetup
import phoneprint.raster.Media
import phoneprint.raster.Paper

/** What the network printer can do right now: the plugged-in printer combined with the user's settings. */
data class Abilities(
    val makeAndModel: String,
    val language: Language?,
    val papers: List<Paper>,
    val paper: Paper,
    val dpi: Int,
    val colour: Boolean,
    val duplex: Boolean,
) {
    val receipt get() = language == Language.ESCPOS

    /** What clients are told to draw at. Receipt printers work at 203 dpi, which few clients know, so they send 300. */
    val clientDpi get() = if (dpi == 600 || dpi == 360) dpi else 300

    /** The most careful margins of our drivers, in hundredths of a millimetre. */
    val margins: Media get() = (language ?: Language.PCL5).driver.media(
        PrintSetup(language ?: Language.PCL5, paper, dpi, colour, duplex, headDots = if (paper == Paper.ROLL_58) 384 else 576),
    )

    /** Apple's list of abilities. The same facts are in the IPP attributes, and iPhones compare them. */
    val urf: List<String> get() = buildList {
        add("V1.4"); add("CP1"); add("IS1"); add("MT1"); add("OB10"); add("PQ3-4-5"); add("RS$clientDpi"); add("W8")
        if (colour) add("SRGB24")
        if (duplex) add("DM1")
    }
}

/** What a request looked like from the outside, to build addresses that work for that client. */
class Origin(val host: String, val port: Int) {
    private val shown = if (host.contains(':')) "[$host]" else host
    val http = "http://$shown:$port"
    val ipp = "ipp://$shown:$port/ipp/print"
}

/** The state part of the description. */
class PrinterState(val code: Int, val reasons: List<String>, val message: String, val accepting: Boolean, val queued: Int, val upTime: Int, val changedAt: Int, val configChangedAt: Int)

object Formats {
    val ALL = listOf("application/octet-stream", "application/pdf", "image/jpeg", "image/png", "image/pwg-raster", "image/urf")
    val PDL = ALL.drop(1)
}

/** Every attribute of the printer, following PWG 5100.14 (IPP Everywhere) and what Apple devices look for. */
object Description {
    fun attributes(name: String, dnsSdName: String, uuid: String, location: String, a: Abilities, o: Origin, s: PrinterState, maxKilobytes: Int): List<Attr> {
        val now = System.currentTimeMillis()
        fun k(n: String, vararg v: String) = Attr(n, Tag.KEYWORD, *v)
        fun k(n: String, v: List<String>) = Attr(n, v.map { Value(Tag.KEYWORD, it) })
        fun i(n: String, vararg v: Int) = Attr(n, Tag.INTEGER, *v.toTypedArray())
        fun e(n: String, vararg v: Int) = Attr(n, Tag.ENUM, *v.toTypedArray())
        fun b(n: String, v: Boolean) = Attr(n, Tag.BOOLEAN, v)
        fun t(n: String, vararg v: String) = Attr(n, Tag.TEXT, *v)
        fun u(n: String, vararg v: String) = Attr(n, Tag.URI, *v)
        fun date(n: String, upTime: Int) = Attr(n, Tag.DATE, Message.date(now - (s.upTime - upTime) * 1000L))
        fun size(p: Paper) = Collection(listOf(i("x-dimension", p.width), i("y-dimension", p.height)))
        val m = a.margins
        fun mediaCol(p: Paper, ready: Boolean = false) = Collection(
            listOfNotNull(
                Attr("media-size", Tag.BEGIN_COLLECTION, size(p)),
                k("media-size-name", p.name),
                i("media-bottom-margin", m.bottom), i("media-left-margin", m.left), i("media-right-margin", m.right), i("media-top-margin", m.top),
                k("media-source", "auto"), k("media-type", "stationery"),
            ),
        )
        val sides = if (a.duplex) listOf("one-sided", "two-sided-long-edge", "two-sided-short-edge") else listOf("one-sided")
        val colours = if (a.colour) listOf("auto", "color", "monochrome") else listOf("auto", "monochrome")
        val dpi = Resolution(a.clientDpi, a.clientDpi)
        val deviceId = "MFG:${a.makeAndModel.substringBefore(' ').filter(Char::isLetterOrDigit).ifEmpty { "Phone" }};MDL:${a.makeAndModel.replace(Regex("[;:,]"), " ")};CMD:PDF,PWGRaster,AppleRaster,JPEG,PNG;"

        return listOfNotNull(
            // Who and where
            u("printer-uri-supported", o.ipp), k("uri-security-supported", "none"), k("uri-authentication-supported", "none"),
            Attr("printer-name", Tag.NAME, name), t("printer-info", name), t("printer-location", location),
            t("printer-make-and-model", a.makeAndModel), t("printer-device-id", deviceId),
            Attr("printer-dns-sd-name", Tag.NAME, dnsSdName), u("printer-uuid", "urn:uuid:$uuid"),
            u("printer-more-info", o.http + "/"), u("printer-supply-info-uri", o.http + "/"),
            u("printer-icons", o.http + "/icon-48.png", o.http + "/icon-128.png", o.http + "/icon-512.png"),
            Attr("printer-geo-location", Tag.UNKNOWN, null), t("printer-organization", ""), t("printer-organizational-unit", ""),
            k("printer-kind", if (a.receipt) "receipt" else "document", "photo"),

            // How it is
            e("printer-state", s.code), k("printer-state-reasons", s.reasons), t("printer-state-message", s.message),
            b("printer-is-accepting-jobs", s.accepting), i("queued-job-count", s.queued), i("printer-up-time", s.upTime),
            Attr("printer-current-time", Tag.DATE, Message.date(now)),
            i("printer-state-change-time", s.changedAt), date("printer-state-change-date-time", s.changedAt),
            i("printer-config-change-time", s.configChangedAt), date("printer-config-change-date-time", s.configChangedAt),
            // USB printers do not tell us their toner level in a standard way, so it is reported as unknown (-2).
            Attr("printer-supply", Tag.OCTETS, "type=toner;maxcapacity=100;level=-2;class=supplyThatIsConsumed;unit=percent;colorantname=black;".toByteArray()),
            t("printer-supply-description", "Toner or ink"),
            Attr("printer-input-tray", Tag.OCTETS, "type=sheetFeedAutoNonRemovableTray;mediafeed=0;mediaxfeed=0;maxcapacity=-2;level=-2;status=0;name=auto;".toByteArray()),

            // The protocol
            k("ipp-versions-supported", "1.1", "2.0"), k("ipp-features-supported", "ipp-everywhere"),
            e("operations-supported", Op.PRINT_JOB, Op.VALIDATE_JOB, Op.CREATE_JOB, Op.SEND_DOCUMENT, Op.CANCEL_JOB, Op.GET_JOB_ATTRIBUTES, Op.GET_JOBS,
                Op.GET_PRINTER_ATTRIBUTES, Op.CANCEL_MY_JOBS, Op.CLOSE_JOB, Op.IDENTIFY_PRINTER),
            Attr("charset-configured", Tag.CHARSET, "utf-8"), Attr("charset-supported", Tag.CHARSET, "us-ascii", "utf-8"),
            Attr("natural-language-configured", Tag.LANGUAGE, "en"), Attr("generated-natural-language-supported", Tag.LANGUAGE, "en"),
            k("compression-supported", "none", "gzip", "deflate"), k("pdl-override-supported", "attempted"),
            b("multiple-document-jobs-supported", false), i("multiple-operation-time-out", 300), k("multiple-operation-time-out-action", "abort-job"),
            k("which-jobs-supported", "completed", "not-completed"), b("job-ids-supported", true), b("preferred-attributes-supported", false),
            k("printer-get-attributes-supported", "document-format"),
            k("identify-actions-supported", "display", "sound"), k("identify-actions-default", "display"),
            k("job-creation-attributes-supported", "copies", "ipp-attribute-fidelity", "job-name", "media", "media-col", "multiple-document-handling", "orientation-requested",
                "output-bin", "overrides", "page-ranges", "print-color-mode", "print-content-optimize", "print-quality", "print-rendering-intent", "print-scaling", "printer-resolution", "sides"),

            // Documents
            Attr("document-format-supported", Formats.ALL.map { Value(Tag.MIME, it) }), Attr("document-format-default", Tag.MIME, "application/octet-stream"),
            Attr("document-format-preferred", Tag.MIME, "image/urf"),
            Attr("job-k-octets-supported", Tag.RANGE, IntRangeValue(0, maxKilobytes)), Attr("pdf-k-octets-supported", Tag.RANGE, IntRangeValue(0, maxKilobytes)),
            Attr("jpeg-k-octets-supported", Tag.RANGE, IntRangeValue(0, minOf(maxKilobytes, 65536))),
            Attr("jpeg-x-dimension-supported", Tag.RANGE, IntRangeValue(0, 16384)), Attr("jpeg-y-dimension-supported", Tag.RANGE, IntRangeValue(1, 16384)),
            k("pdf-versions-supported", "adobe-1.3", "adobe-1.4", "adobe-1.5", "adobe-1.6", "iso-32000-1_2008"),
            k("urf-supported", a.urf),
            Attr("pwg-raster-document-resolution-supported", Tag.RESOLUTION, dpi),
            k("pwg-raster-document-type-supported", if (a.colour) listOf("black_1", "black_8", "sgray_8", "srgb_8") else listOf("black_1", "black_8", "sgray_8")),
            k("pwg-raster-document-sheet-back", "normal"),

            // Choices in the print dialog
            b("color-supported", a.colour), i("pages-per-minute", 10), if (a.colour) i("pages-per-minute-color", 5) else null, Attr("copies-supported", Tag.RANGE, IntRangeValue(1, MAX_COPIES)), i("copies-default", 1),
            b("page-ranges-supported", true), k("overrides-supported", "document-number", "pages"),
            k("sides-supported", sides), k("sides-default", "one-sided"),
            k("print-color-mode-supported", colours), k("print-color-mode-default", if (a.colour) "color" else "monochrome"),
            e("print-quality-supported", 3, 4, 5), e("print-quality-default", 4),
            Attr("printer-resolution-supported", Tag.RESOLUTION, dpi), Attr("printer-resolution-default", Tag.RESOLUTION, dpi),
            k("print-scaling-supported", "auto", "auto-fit", "fill", "fit", "none"), k("print-scaling-default", "auto"),
            k("print-content-optimize-supported", "auto"), k("print-content-optimize-default", "auto"),
            k("print-rendering-intent-supported", "auto"), k("print-rendering-intent-default", "auto"),
            e("finishings-supported", 3), e("finishings-default", 3),
            e("orientation-requested-supported", 3, 4, 5, 6), Attr("orientation-requested-default", Tag.NO_VALUE, null),
            k("output-bin-supported", "face-down"), k("output-bin-default", "face-down"),
            i("number-up-supported", 1), i("number-up-default", 1),
            k("multiple-document-handling-supported", "separate-documents-collated-copies"), k("multiple-document-handling-default", "separate-documents-collated-copies"),
            k("job-hold-until-supported", "no-hold"), k("job-hold-until-default", "no-hold"),
            k("job-sheets-supported", "none"), k("job-sheets-default", "none"),
            i("job-priority-supported", 1), i("job-priority-default", 50),

            // Paper
            k("media-supported", a.papers.map { it.name }), k("media-default", a.paper.name), k("media-ready", a.paper.name),
            k("media-type-supported", "stationery"), k("media-type-default", "stationery"), k("media-source-supported", "auto"), k("media-source-default", "auto"),
            i("media-bottom-margin-supported", m.bottom), i("media-left-margin-supported", m.left), i("media-right-margin-supported", m.right), i("media-top-margin-supported", m.top),
            Attr("media-size-supported", a.papers.map { Value(Tag.BEGIN_COLLECTION, size(it)) }),
            k("media-col-supported", "media-bottom-margin", "media-left-margin", "media-right-margin", "media-size", "media-size-name", "media-source", "media-top-margin", "media-type"),
            Attr("media-col-default", Tag.BEGIN_COLLECTION, mediaCol(a.paper)), Attr("media-col-ready", Tag.BEGIN_COLLECTION, mediaCol(a.paper)),
            Attr("media-col-database", a.papers.map { Value(Tag.BEGIN_COLLECTION, mediaCol(it)) }),
        )
    }

    const val MAX_COPIES = 99
    private val template = setOf(
        "copies", "finishings", "job-hold-until", "job-priority", "job-sheets", "media", "media-bottom-margin", "media-col", "media-left-margin", "media-right-margin", "media-size", "media-source",
        "media-top-margin", "media-type", "multiple-document-handling", "number-up", "orientation-requested", "output-bin", "overrides", "page-ranges",
        "print-color-mode", "print-content-optimize", "print-quality", "print-rendering-intent", "print-scaling", "printer-resolution", "sides",
    )
    private fun isTemplate(n: String) = listOf("-supported", "-default", "-ready", "-database").any { n.endsWith(it) && n.removeSuffix(it) in template }

    /** Picks what was asked for, by name or by group. The paper list is long and only given by name, as the standard says. */
    fun select(all: List<Attr>, requested: List<String>): List<Attr> {
        if (requested.isEmpty()) return all.filter { it.name != "media-col-database" }
        val want = requested.toSet()
        return all.filter {
            it.name in want || it.name != "media-col-database" && ("all" in want || (if (isTemplate(it.name)) "job-template" else "printer-description") in want)
        }
    }
}
