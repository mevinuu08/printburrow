package phoneprint.http

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.BindException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class Request(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: InputStream,
    val client: InetAddress,
    val local: InetAddress,
    val port: Int,
) {
    fun header(name: String) = headers[name.lowercase()]
    /** The name the client used for us, without the port. */
    val host: String get() = hostOf(header("host") ?: "")

    companion object {
        fun hostOf(header: String): String = if (header.startsWith("[")) header.substringBefore("]").drop(1) else header.substringBefore(":")
    }
}

class Response(val status: Int, val type: String, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
    companion object {
        fun text(status: Int, text: String) = Response(status, "text/plain; charset=utf-8", text.toByteArray())
    }
}

/**
 * A small HTTP/1.1 server with hard limits, made for a home network.
 *
 * [allow] decides by address whether a client may talk to us at all.
 */
class HttpServer(
    private val port: Int,
    private val allow: (client: InetAddress, local: InetAddress) -> Boolean,
    private val handler: (Request) -> Response,
    private val log: (String) -> Unit = {},
) {
    private val perClient = HashMap<InetAddress, Int>()
    private val open = Collections.synchronizedSet(HashSet<Socket>())
    private val pool = ThreadPoolExecutor(0, MAX_CONNECTIONS, 20, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "http").apply { isDaemon = true }
    }
    @Volatile private var socket: ServerSocket? = null

    /** When a connection must be done with what it is doing now, and otherwise is closed. The waiting time of a socket
     * is only about the next byte, so without this a few slow devices could keep everybody else out. */
    private val deadlines = java.util.concurrent.ConcurrentHashMap<Socket, () -> Boolean>()
    internal var headerSeconds = 20
    internal var answerSeconds = 40
    internal var bodySeconds = 120
    private fun within(client: Socket, seconds: Int) { val end = System.nanoTime() + seconds * 1_000_000_000L; deadlines[client] = { System.nanoTime() - end > 0 }; synchronized(watched) { watched.notifyAll() } }
    private val watched = Object()

    private fun watch(server: ServerSocket) {
        while (!server.isClosed) {
            // Nobody there: rest until somebody is.
            synchronized(watched) { if (deadlines.isEmpty() && !server.isClosed) watched.wait(600_000) }
            Thread.sleep(1000)
            for ((client, late) in deadlines) if (late()) { deadlines.remove(client); log("http: ${client.inetAddress} was too slow"); client.closeQuietly() }
        }
    }

    val boundPort: Int get() = socket?.localPort ?: port

    @Throws(IOException::class)
    fun start() {
        // After a change of Wi-Fi the old socket may need a moment to let go of the port.
        var tries = 0
        var s: ServerSocket
        while (true) {
            s = ServerSocket()
            s.reuseAddress = true
            try { s.bind(InetSocketAddress(port), 50); break } catch (e: BindException) { s.closeQuietly(); if (++tries == 10) throw e; Thread.sleep(200) }
        }
        socket = s
        Thread({ accept(s) }, "http-accept").apply { isDaemon = true }.start()
        Thread({ watch(s) }, "http-watch").apply { isDaemon = true }.start()
    }

    fun stop() {
        socket?.closeQuietly()
        socket = null
        synchronized(watched) { watched.notifyAll() }
        synchronized(open) { open.toList() }.forEach { it.closeQuietly() }
        pool.shutdown()
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try { server.accept() } catch (e: IOException) {
                if (server.isClosed) return
                Thread.sleep(100) // For example, out of file handles: do not spin.
                continue
            }
            val address = client.inetAddress
            if (!allow(address, client.localAddress) || !enter(address)) { client.closeQuietly(); continue }
            open += client
            try {
                pool.execute {
                    try { serve(client) } catch (e: IOException) { /* The client went away. */ } catch (e: RuntimeException) { log("http: $e") }
                    finally { deadlines.remove(client); client.closeQuietly(); open -= client; leave(address) }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                client.closeQuietly(); open -= client; leave(address)
            }
        }
    }

    private fun enter(a: InetAddress) = synchronized(perClient) {
        val n = perClient[a] ?: 0
        if (n >= MAX_PER_CLIENT && !a.isLoopbackAddress) false else { perClient[a] = n + 1; true }
    }

    private fun leave(a: InetAddress) = synchronized(perClient) {
        val n = (perClient[a] ?: 1) - 1
        if (n <= 0) perClient.remove(a) else perClient[a] = n
    }

    private fun serve(client: Socket) {
        client.soTimeout = IDLE_MS
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
        val out = client.getOutputStream()
        while (true) {
            deadlines.remove(client)
            input.mark(1); if (input.read() < 0) return; input.reset()
            within(client, headerSeconds)
            val line = readLine(input, 4096, eofOk = true) ?: return
            if (line.isEmpty()) continue
            val parts = line.split(' ')
            if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return write(out, Response.text(400, "Bad request"), true, false)
            val headers = HashMap<String, String>()
            while (true) {
                val h = readLine(input, 8192) ?: return
                if (h.isEmpty()) break
                if (headers.size >= 60) return write(out, Response.text(431, "Too many headers"), true, false)
                val colon = h.indexOf(':')
                if (colon <= 0) return write(out, Response.text(400, "Bad header"), true, false)
                headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
            }
            val chunked = headers["transfer-encoding"]?.lowercase() == "chunked"
            if (headers["transfer-encoding"] != null && (!chunked || headers["content-length"] != null)) {
                return write(out, Response.text(400, "Bad transfer encoding"), true, false)
            }
            val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: return write(out, Response.text(400, "Bad length"), true, false) } ?: 0L
            val expects = headers["expect"]?.lowercase() == "100-continue"
            var continued = false
            val body: Body = (if (chunked) ChunkedBody(input) else FixedBody(input, length)).apply {
                onFirstRead = { if (expects && !continued) { continued = true; out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush() } }
            }
            val path = parts[1].let { if (it.startsWith("http://")) "/" + it.substring(7).substringAfter('/', "") else it }
            val head = parts[0] == "HEAD"
            val request = Request(if (head) "GET" else parts[0], path, headers, body, client.inetAddress, client.localAddress, client.localPort)
            val began = System.nanoTime()
            // Slow is fine, a phone may still be drawing the next page. Next to nothing for minutes is not.
            deadlines[client] = { val s = (System.nanoTime() - began) / 1_000_000_000L; !body.finished && s > bodySeconds && body.count / s < BODY_BYTES_PER_S }
            val response = try {
                handler(request)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                log("request failed: $e")
                Response.text(500, "Internal error")
            }
            // An unread body must be read or the connection closed. Closing too early would lose our answer.
            val unread = !body.finished && !(expects && !continued)
            var close = parts[2] == "HTTP/1.0" || headers["connection"]?.lowercase()?.contains("close") == true || (expects && !continued)
            if (unread && !body.drain(MAX_DRAIN)) close = true
            within(client, answerSeconds)
            write(out, response, close, head)
            if (close) {
                try { client.shutdownOutput(); client.soTimeout = 500; body.drain(MAX_DRAIN) } catch (e: IOException) { }
                return
            }
        }
    }

    private fun write(out: java.io.OutputStream, r: Response, close: Boolean, head: Boolean) {
        val s = StringBuilder("HTTP/1.1 ${r.status} ${reason(r.status)}\r\n")
        s.append("Content-Type: ${r.type}\r\nContent-Length: ${r.body.size}\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\n")
        r.headers.forEach { (k, v) -> s.append("$k: $v\r\n") }
        if (close) s.append("Connection: close\r\n")
        s.append("\r\n")
        val headBytes = s.toString().toByteArray()
        out.write(if (head) headBytes else headBytes + r.body)
        out.flush()
    }

    private abstract class Body : InputStream() {
        var onFirstRead: () -> Unit = {}
        @Volatile var count = 0L; protected set
        abstract val finished: Boolean
        private val one = ByteArray(1)
        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255

        /** Reads and forgets the rest. False when there is more than [max], or it takes too long. */
        fun drain(max: Long): Boolean {
            val buffer = ByteArray(16 * 1024)
            val deadline = System.nanoTime() + 3_000_000_000
            var left = max
            while (!finished) {
                val n = try { read(buffer, 0, buffer.size) } catch (e: IOException) { return false }
                if (n < 0) return true
                left -= n
                if (left < 0 || System.nanoTime() > deadline) return false
            }
            return true
        }
    }

    private class FixedBody(private val input: InputStream, private var left: Long) : Body() {
        override val finished get() = left <= 0
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            if (len == 0) return 0
            onFirstRead()
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("client disconnected")
            left -= n; count += n
            return n
        }
    }

    private class ChunkedBody(private val input: InputStream) : Body() {
        private var left = 0L
        private var first = true
        private var done = false
        override val finished get() = done
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (len == 0) return 0
            onFirstRead()
            if (left == 0L) {
                if (!first && readLine(input, 16) != "") throw IOException("bad chunk")
                first = false
                val size = readLine(input, 256) ?: throw EOFException()
                left = size.substringBefore(';').trim().takeIf { it.length in 1..15 }?.toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("bad chunk")
                if (left == 0L) {
                    var trailers = 0
                    while (!readLine(input, 4096).isNullOrEmpty()) if (++trailers > 20) throw IOException("too many trailers")
                    done = true
                    return -1
                }
            }
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("client disconnected")
            left -= n; count += n
            return n
        }
    }

    companion object {
        const val MAX_CONNECTIONS = 24
        const val MAX_PER_CLIENT = 10
        private const val IDLE_MS = 30_000
        private const val BODY_BYTES_PER_S = 200
        private const val MAX_DRAIN = 4L * 1024 * 1024

        private fun readLine(input: InputStream, max: Int, eofOk: Boolean = false): String? {
            val s = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) { if (eofOk && s.isEmpty()) return null else throw EOFException() }
                if (c == '\n'.code) return s.toString().removeSuffix("\r")
                if (s.length >= max) throw IOException("line too long")
                s.append(c.toChar())
            }
        }

        private fun reason(status: Int) = when (status) {
            200 -> "OK"; 303 -> "See Other"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 413 -> "Content Too Large"; 415 -> "Unsupported Media Type"
            431 -> "Request Header Fields Too Large"; 503 -> "Service Unavailable"; else -> "Error"
        }
    }
}

internal fun java.io.Closeable.closeQuietly() = try { close() } catch (e: IOException) { }
