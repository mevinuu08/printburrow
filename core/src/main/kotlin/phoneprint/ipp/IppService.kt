package phoneprint.ipp

import phoneprint.job.Job
import phoneprint.job.JobOptions
import phoneprint.job.JobState
import phoneprint.job.PrintQueue
import phoneprint.job.RefusedException
import phoneprint.job.TooLargeException
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Answers IPP requests. Knows the protocol; what the printer is and does comes from [host]. */
class IppService(private val queue: PrintQueue, private val host: Host) {
    interface Host {
        fun attributes(origin: Origin): List<Attr>
        /** Whether the printer can take jobs at all: not when it has a language we do not speak. */
        fun accepting(): Boolean
        /** Whether this device must first be allowed by the user. */
        fun mustAsk(client: String): Boolean
        /** A job came from a device that is not allowed yet. */
        fun ask(client: String, user: String)
        fun identify(message: String)
        fun upTime(): Int
        fun upTimeOf(millis: Long): Int
    }

    fun handle(input: InputStream, client: String, origin: Origin): Message {
        val request = try { Message.decode(input) } catch (e: IppException) {
            return Message(1, 1, e.status, 1).also { it.groups += operationGroup(e.message) }
        }
        val major = if (request.major == 1) 1 else 2
        val answer = { code: Int, text: String? -> Message(major, if (major == 1) 1 else 0, code, request.requestId).also { it.groups += operationGroup(text) } }
        return try {
            check(request)
            when (request.code) {
                Op.PRINT_JOB -> printJob(request, input, client, origin, answer)
                Op.VALIDATE_JOB -> { validate(request); answer(accepted(request), null).withUnsupported(request) }
                Op.CREATE_JOB -> createJob(request, client, origin, answer)
                Op.SEND_DOCUMENT -> sendDocument(request, input, client, origin, answer)
                Op.CANCEL_JOB -> {
                    val job = job(request)
                    if (job.client != client) refuse(Status.FORBIDDEN, "Only the device that sent a job can cancel it")
                    if (!queue.cancel(job, "Cancelled by the sender")) refuse(Status.NOT_POSSIBLE, "The job is already finished")
                    answer(Status.OK, null)
                }
                Op.CANCEL_MY_JOBS -> {
                    val ids = request.op("job-ids")?.values?.mapNotNull { it.v as? Int }
                    val mine = queue.list().filter { it.client == client && (ids == null || it.id in ids) }
                    if (ids != null && ids.any { id -> mine.none { it.id == id } }) refuse(Status.NOT_FOUND, "No such job")
                    mine.forEach { queue.cancel(it, "Cancelled by the sender") }
                    answer(Status.OK, null)
                }
                Op.CLOSE_JOB -> { job(request); answer(Status.OK, null) }
                Op.GET_JOB_ATTRIBUTES -> answer(Status.OK, null).also { it.groups += jobGroup(job(request), client, origin, requested(request)) }
                Op.GET_JOBS -> getJobs(request, client, origin, answer)
                Op.GET_PRINTER_ATTRIBUTES -> {
                    request.op("document-format")?.string?.let { if (it !in Formats.ALL) refuse(Status.FORMAT_NOT_SUPPORTED, "This format is not supported") }
                    val all = host.attributes(origin)
                    answer(Status.OK, null).also { it.groups += Group(Tag.PRINTER, Description.select(all, requested(request)).toMutableList()) }
                }
                Op.IDENTIFY_PRINTER -> { host.identify(request.op("message")?.string?.take(200) ?: ""); answer(Status.OK, null) }
                else -> answer(Status.OPERATION_NOT_SUPPORTED, "Not supported")
            }
        } catch (e: IppException) {
            answer(e.status, e.message)
        } catch (e: RefusedException) {
            answer(if (e.busy) Status.BUSY else Status.NOT_POSSIBLE, e.message)
        } catch (e: TooLargeException) {
            answer(Status.ENTITY_TOO_LARGE, e.message)
        }
    }

    private fun refuse(status: Int, text: String): Nothing = throw IppException(text, status)

    /** The checks that RFC 8011 asks for on every request. */
    private fun check(r: Message) {
        if (r.major !in 1..2) refuse(Status.VERSION_NOT_SUPPORTED, "Only IPP 1.1 and 2.0 are supported")
        if (r.requestId <= 0) refuse(Status.BAD_REQUEST, "Bad request-id")
        val g = r.groups.firstOrNull()?.takeIf { it.tag == Tag.OPERATION } ?: refuse(Status.BAD_REQUEST, "Operation attributes are missing")
        if (g.attrs.getOrNull(0)?.name != "attributes-charset" || g.attrs.getOrNull(1)?.name != "attributes-natural-language") refuse(Status.BAD_REQUEST, "attributes-charset and attributes-natural-language must come first")
        if (g.attrs[0].string?.lowercase() !in setOf("utf-8", "us-ascii")) refuse(Status.CHARSET_NOT_SUPPORTED, "Only utf-8 and us-ascii are supported")
        if (r.groups.zipWithNext().any { (a, b) -> a.tag > b.tag || a.tag == Tag.OPERATION && b.tag == Tag.OPERATION }) refuse(Status.BAD_REQUEST, "Attribute groups are out of order")
        val uri = r.op("printer-uri")?.string ?: r.op("job-uri")?.string ?: refuse(Status.BAD_REQUEST, "printer-uri is missing")
        val path = uri.substringAfter("://", "").let { if ('/' in it) "/" + it.substringAfter('/') else "/" }.substringBefore('?').trimEnd('/')
        if (r.op("printer-uri") != null && path !in setOf("/ipp/print", "/ipp", "")) refuse(Status.NOT_FOUND, "No such printer")
    }

    private fun job(r: Message): Job {
        val id = r.op("job-id")?.int ?: r.op("job-uri")?.string?.substringAfterLast('/')?.toIntOrNull() ?: refuse(Status.BAD_REQUEST, "job-id is missing")
        return queue.find(id) ?: refuse(Status.NOT_FOUND, "No such job")
    }

    private fun requested(r: Message) = r.op("requested-attributes")?.strings ?: emptyList()

    private fun validate(r: Message) {
        if (!host.accepting()) refuse(Status.NOT_ACCEPTING, "The connected printer is not supported")
        r.op("document-format")?.string?.let { if (it !in Formats.ALL) refuse(Status.FORMAT_NOT_SUPPORTED, "This format is not supported") }
        r.op("compression")?.string?.let { if (it !in COMPRESSIONS) refuse(Status.COMPRESSION_NOT_SUPPORTED, "This compression is not supported") }
        if (r.op("ipp-attribute-fidelity")?.bool == true && unsupported(r).isNotEmpty()) refuse(Status.ATTRIBUTES_NOT_SUPPORTED, "Some options are not supported")
    }

    /** Job options that we cannot honour. They are ignored unless the client insists. */
    private fun unsupported(r: Message): List<Attr> {
        val attrs = r.group(Tag.JOB)?.attrs ?: return emptyList()
        val all = host.attributes(Origin("localhost", 0))
        fun known(name: String) = all.firstOrNull { it.name == name }?.values?.map { it.v } ?: emptyList()
        return attrs.filter { a ->
            when (a.name) {
                "copies" -> a.int !in 1..Description.MAX_COPIES
                "sides", "print-color-mode", "media", "print-scaling", "output-bin", "multiple-document-handling", "print-content-optimize", "print-rendering-intent", "job-hold-until", "job-sheets" -> a.string !in known(a.name + "-supported")
                "print-quality", "orientation-requested", "finishings", "number-up" -> a.values.any { it.v !in known(a.name + "-supported") }
                "printer-resolution" -> a.values.firstOrNull()?.v !in known("printer-resolution-supported")
                "media-col" -> {
                    val size = a.collection?.get("media-size")?.collection
                    size != null && all.first { it.name == "media-size-supported" }.values.none { v ->
                        val s = v.v as Collection
                        s["x-dimension"]?.int == size["x-dimension"]?.int && s["y-dimension"]?.int == size["y-dimension"]?.int
                    }
                }
                "page-ranges" -> a.values.any { val x = it.v as? IntRangeValue; x == null || x.low < 1 || x.high < x.low }
                "job-priority", "job-name", "overrides" -> false
                else -> true
            }
        }
    }

    private fun accepted(r: Message) = if (unsupported(r).isEmpty()) Status.OK else Status.OK_IGNORED

    private fun Message.withUnsupported(r: Message) = also { m ->
        val bad = unsupported(r)
        if (bad.isNotEmpty()) m.groups += Group(Tag.UNSUPPORTED_GROUP, bad.toMutableList())
    }

    private fun options(r: Message): JobOptions {
        val g = r.group(Tag.JOB)
        val sides = g?.get("sides")?.string
        return JobOptions(
            copies = (g?.get("copies")?.int ?: 1).coerceIn(1, Description.MAX_COPIES),
            colour = g?.get("print-color-mode")?.string.let { it == null || it == "auto" || it == "color" },
            duplex = sides?.startsWith("two-sided") == true,
            duplexShortEdge = sides == "two-sided-short-edge",
            fill = g?.get("print-scaling")?.string == "fill",
            pages = g?.get("page-ranges")?.values?.mapNotNull { (it.v as? IntRangeValue)?.let { x -> x.low..x.high } }?.take(100) ?: emptyList(),
        )
    }

    private fun newJob(r: Message, client: String): Job {
        val name = r.op("job-name")?.string ?: r.op("document-name")?.string ?: ""
        val user = r.op("requesting-user-name")?.string ?: ""
        val held = host.mustAsk(client)
        val job = queue.create(name, user, client, options(r), held)
        if (held) host.ask(client, job.user)
        return job
    }

    private fun receive(job: Job, r: Message, input: InputStream) {
        val body = when (r.op("compression")?.string) {
            "gzip" -> GZIPInputStream(input)
            "deflate" -> InflaterInputStream(input, Inflater(true))
            else -> input
        }
        try { queue.receive(job, body) } catch (e: TooLargeException) { throw e } catch (e: RefusedException) { throw e } catch (e: IOException) {
            refuse(if (job.format == null && job.bytes > 0) Status.FORMAT_NOT_SUPPORTED else Status.BAD_REQUEST, e.message ?: "The document did not arrive")
        }
    }

    private fun printJob(r: Message, input: InputStream, client: String, o: Origin, answer: (Int, String?) -> Message): Message {
        validate(r)
        val job = newJob(r, client)
        try { receive(job, r, input) } catch (e: IppException) { throw e }
        return answer(accepted(r), null).also { it.groups += jobGroup(job, client, o, BRIEF) }.withUnsupported(r).ordered()
    }

    private fun createJob(r: Message, client: String, o: Origin, answer: (Int, String?) -> Message): Message {
        validate(r)
        return answer(accepted(r), null).also { it.groups += jobGroup(newJob(r, client), client, o, BRIEF) }.withUnsupported(r).ordered()
    }

    private fun sendDocument(r: Message, input: InputStream, client: String, o: Origin, answer: (Int, String?) -> Message): Message {
        val job = job(r)
        if (job.client != client) refuse(Status.FORBIDDEN, "This job belongs to another device")
        val last = r.op("last-document")?.bool ?: refuse(Status.BAD_REQUEST, "last-document is missing")
        r.op("document-format")?.string?.let { if (it !in Formats.ALL) refuse(Status.FORMAT_NOT_SUPPORTED, "This format is not supported") }
        r.op("compression")?.string?.let { if (it !in COMPRESSIONS) refuse(Status.COMPRESSION_NOT_SUPPORTED, "This compression is not supported") }
        if (job.state.finished) refuse(Status.NOT_POSSIBLE, "The job is already finished")
        if (!job.incoming) {
            // Some clients close a job with an empty last document.
            if (last && input.read() < 0) return answer(Status.OK, null).also { it.groups += jobGroup(job, client, o, BRIEF) }
            refuse(Status.MULTIPLE_DOCUMENTS_NOT_SUPPORTED, "Only one document per job is supported")
        }
        receive(job, r, input)
        return answer(Status.OK, null).also { it.groups += jobGroup(job, client, o, BRIEF) }
    }

    private fun getJobs(r: Message, client: String, o: Origin, answer: (Int, String?) -> Message): Message {
        val which = r.op("which-jobs")?.string ?: "not-completed"
        if (which !in setOf("completed", "not-completed")) {
            return answer(Status.ATTRIBUTES_NOT_SUPPORTED, "This which-jobs value is not supported").also { it.groups += Group(Tag.UNSUPPORTED_GROUP, mutableListOf(Attr("which-jobs", Tag.KEYWORD, which))) }
        }
        val mine = r.op("my-jobs")?.bool == true
        val user = r.op("requesting-user-name")?.string
        val ids = r.op("job-ids")?.values?.mapNotNull { it.v as? Int }
        val limit = r.op("limit")?.int?.coerceAtLeast(1) ?: Int.MAX_VALUE
        val wanted = requested(r).ifEmpty { listOf("job-uri", "job-id") }
        val jobs = queue.list().filter { if (ids != null) it.id in ids else it.state.finished == (which == "completed") && (!mine || it.client == client && (user == null || it.user == user)) }
        return answer(Status.OK, null).also { m -> (if (which == "completed") jobs.reversed() else jobs).take(limit).forEach { m.groups += jobGroup(it, client, o, wanted) } }
    }

    private fun Message.ordered() = also { it.groups.sortBy { g -> if (g.tag == Tag.UNSUPPORTED_GROUP) 3 else g.tag * 2 } }

    private fun jobGroup(j: Job, client: String, o: Origin, requested: List<String>): Group {
        val mine = j.client == client
        val reason = when (j.state) {
            JobState.WAITING -> if (j.incoming) "job-incoming" else "none"
            JobState.HELD -> "job-hold-until-specified"
            JobState.PRINTING -> "job-printing"
            JobState.STOPPED -> "printer-stopped"
            JobState.CANCELLED -> "job-canceled-by-user"
            JobState.FAILED -> "aborted-by-system"
            JobState.DONE -> "job-completed-successfully"
        }
        fun time(n: String, millis: Long) = if (millis == 0L) Attr(n, Tag.NO_VALUE, null) else Attr(n, Tag.INTEGER, host.upTimeOf(millis))
        fun date(n: String, millis: Long) = if (millis == 0L) Attr(n, Tag.NO_VALUE, null) else Attr(n, Tag.DATE, Message.date(millis))
        val x = j.options
        val description = listOf(
            Attr("job-id", Tag.INTEGER, j.id), Attr("job-uri", Tag.URI, "${o.ipp}/${j.id}"), Attr("job-uuid", Tag.URI, "urn:uuid:" + java.util.UUID.nameUUIDFromBytes("${j.created}/${j.id}".toByteArray())),
            Attr("job-printer-uri", Tag.URI, o.ipp),
            Attr("job-state", Tag.ENUM, j.state.code), Attr("job-state-reasons", Tag.KEYWORD, reason), Attr("job-state-message", Tag.TEXT, j.message),
            // Other people's document names are nobody's business.
            Attr("job-name", Tag.NAME, if (mine) j.name else "Private"), Attr("job-originating-user-name", Tag.NAME, if (mine) j.user else "Private"),
            Attr("job-printer-up-time", Tag.INTEGER, host.upTime()),
            time("time-at-creation", j.created), time("time-at-processing", j.started), time("time-at-completed", j.finished),
            date("date-time-at-creation", j.created), date("date-time-at-processing", j.started), date("date-time-at-completed", j.finished),
            Attr("job-impressions-completed", Tag.INTEGER, j.pagesDone), Attr("job-media-sheets-completed", Tag.INTEGER, j.pagesDone), Attr("job-k-octets", Tag.INTEGER, ((j.bytes + 1023) / 1024).toInt()),
        )
        val template = listOf(
            Attr("copies", Tag.INTEGER, x.copies),
            Attr("sides", Tag.KEYWORD, if (!x.duplex) "one-sided" else if (x.duplexShortEdge) "two-sided-short-edge" else "two-sided-long-edge"),
            Attr("print-color-mode", Tag.KEYWORD, if (x.colour) "auto" else "monochrome"),
        )
        val want = requested.toSet()
        val every = want.isEmpty() || "all" in want
        val out = description.filter { every || "job-description" in want || it.name in want } + template.filter { every || "job-template" in want || it.name in want }
        return Group(Tag.JOB, out.toMutableList())
    }

    companion object {
        private val COMPRESSIONS = setOf("none", "gzip", "deflate")
        private val BRIEF = listOf("job-id", "job-uri", "job-state", "job-state-reasons", "job-state-message")

        private fun operationGroup(text: String?) = Group(Tag.OPERATION).apply {
            attrs += Attr("attributes-charset", Tag.CHARSET, "utf-8")
            attrs += Attr("attributes-natural-language", Tag.LANGUAGE, "en")
            if (text != null) attrs += Attr("status-message", Tag.TEXT, text.take(250))
        }
    }
}
