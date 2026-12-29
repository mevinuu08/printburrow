package phoneprint

import phoneprint.http.Request
import phoneprint.http.Response
import phoneprint.job.Job
import phoneprint.job.JobOptions
import phoneprint.job.JobState
import java.io.IOException
import java.net.URLDecoder
import java.security.SecureRandom

/** The small web page of the printer: its state, how to add it, and a way to print from devices that have no print window. */
internal class WebPages(private val server: PrintServer, private val asset: (String) -> ByteArray?) {
    /** Only our own page knows this, so another web site cannot print through a visitor's browser. */
    private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun resource(name: String) = WebPages::class.java.getResourceAsStream("/phoneprint/$name")!!.use { String(it.readBytes()) }

    fun serve(r: Request, client: String): Response {
        val path = r.path.substringBefore('?')
        val query = r.path.substringAfter('?', "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to decode(it.substringAfter('=')) }
        if (r.method == "GET") return when {
            path == "/" || path == "/ipp/print" || path == "/index.html" -> Response(200, "text/html; charset=utf-8", page(r).toByteArray(), HEADERS)
            path == "/status" -> Response(200, "application/json", status(client).toByteArray())
            path.startsWith("/icon-") && path.endsWith(".png") -> asset(path.drop(1))?.let { Response(200, "image/png", it) } ?: Response.text(404, "Not found")
            else -> Response.text(404, "Not found")
        }
        if (r.method != "POST") return Response.text(405, "Not allowed")
        if (!server.config.webPrinting) return Response.text(403, "Printing from this page is switched off")
        val origin = r.header("origin")
        if (r.header("x-print-token") != token || origin != null && origin != "http://" + r.header("host")) return Response.text(403, "Please reload this page and try again")
        return when (path) {
            "/print" -> print(r, query, client)
            "/cancel" -> {
                val job = query["id"]?.toIntOrNull()?.let { server.queue.find(it) }?.takeIf { it.client == client } ?: return Response.text(404, "No such document")
                server.queue.cancel(job, "Cancelled by the sender")
                Response.text(200, "Cancelled")
            }
            else -> Response.text(404, "Not found")
        }
    }

    private fun print(r: Request, q: Map<String, String>, client: String): Response {
        if (server.printerId != null && !server.usable) return Response.text(503, "The connected printer is not supported")
        if ((r.header("content-length")?.toLongOrNull() ?: 0) > server.config.maxMegabytes * 1024L * 1024) return Response.text(413, "This file is too large")
        val options = JobOptions(
            copies = (q["copies"]?.toIntOrNull() ?: 1).coerceIn(1, 99), colour = q["mono"] != "1", duplex = q["duplex"] == "1", fill = q["fill"] == "1",
        )
        return try {
            server.submit(q["name"] ?: "Document", "Web page", client, options, r.body)
            Response.text(200, if (server.mustAsk(client)) "Sent. It prints after someone allows it on the phone." else if (server.printerId == null) "Sent. It prints when the printer is plugged in." else "Sent to the printer.")
        } catch (e: IOException) {
            Response.text(415, e.message ?: "This file could not be printed")
        }
    }

    private fun decode(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (e: IllegalArgumentException) { "" }

    private fun page(r: Request): String {
        val s = server.state()
        val a = server.abilities()
        val options = buildString {
            if (a.colour) append("<label><input type=\"checkbox\" id=\"mono\"> Black and white</label>")
            if (a.duplex) append("<label><input type=\"checkbox\" id=\"duplex\"> Both sides</label>")
            append("<label><input type=\"checkbox\" id=\"fill\"> Fill the page with the photo</label>")
        }
        val web = server.config.webPrinting
        val values = mapOf(
            "NAME" to escape(server.announcedName), "STATE" to escape(s.message), "BAD" to if (s.code == 5) " bad" else "", "OPTIONS" to options, "TOKEN" to token,
            "HOST" to escape(r.header("host") ?: ""),
        )
        fun fill(t: String) = Regex("\\{\\{([A-Z]+)\\}\\}").replace(t) { values[it.groupValues[1]] ?: "" }
        return fill(
            resource("page.html")
                .replace("{{FORM}}", if (web) resource("form.html") else "")
                .replace("{{SCRIPT}}", if (web) "<script>${resource("page.js")}</script>" else ""),
        )
    }

    private fun status(client: String): String {
        val s = server.state()
        val jobs = server.queue.list().filter { it.client == client }.takeLast(8).reversed().joinToString(",") {
            "{\"id\":${it.id},\"name\":${json(it.name)},\"state\":${json(words(it))},\"open\":${!it.state.finished}}"
        }
        return "{\"ok\":${s.code != 5},\"state\":${json(s.message)},\"jobs\":[$jobs]}"
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    companion object {
        private val HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'",
            "X-Frame-Options" to "DENY", "Referrer-Policy" to "no-referrer",
        )

        fun json(s: String) = buildString {
            append('"')
            for (c in s) when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c < ' ' || c == '<' || c == '\u2028' || c == '\u2029' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
            append('"')
        }

        fun words(j: Job): String = when (j.state) {
            JobState.WAITING -> if (j.incoming) "Arriving" else "Waiting"
            JobState.HELD -> j.message
            JobState.PRINTING -> if (j.cancelled) "Stopping" else if (j.pagesDone > 0) "Printing, page ${j.pagesDone + 1}" else "Printing"
            JobState.STOPPED, JobState.FAILED -> j.message
            JobState.CANCELLED -> j.message.ifEmpty { "Cancelled" }
            JobState.DONE -> if (j.pagesDone == 1) "Printed, 1 page" else "Printed, ${j.pagesDone} pages"
        }
    }
}
