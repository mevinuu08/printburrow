package phoneprint.job

import java.io.IOException
import java.io.OutputStream

/**
 * Passes on what is written to it from a thread of its own, in order, so that the next part of a page is made while the
 * last one is still on its way. Holds at most [blocks] pieces of 64 kB; then the writer has to wait.
 *
 * When [send] fails, everything after it is dropped and the writer gets the same exception at its next write or flush.
 */
class Ahead(private val blocks: Int, name: String, private val send: (ByteArray, Int) -> Unit) : OutputStream() {
    private class Block { val bytes = ByteArray(SIZE); var used = 0 }

    private val lock = Object()
    private val ready = ArrayDeque<Block>()
    private val spare = ArrayDeque<Block>()
    private var made = 0
    private var sending = false
    private var closed = false
    private var failure: Throwable? = null
    private var current: Block? = null
    private val thread = Thread(::pass, name).apply { isDaemon = true; start() }

    override fun write(b: Int) { val c = room(); c.bytes[c.used++] = b.toByte() }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var at = off; var left = len
        while (left > 0) {
            val c = room()
            val n = minOf(left, SIZE - c.used)
            System.arraycopy(b, at, c.bytes, c.used, n)
            c.used += n; at += n; left -= n
        }
    }

    private fun room(): Block {
        current?.let { if (it.used < SIZE) return it }
        hand()
        synchronized(lock) {
            while (failure == null && spare.isEmpty() && made == blocks) lock.wait()
            check()
            return (spare.removeFirstOrNull() ?: Block().also { made++ }).also { current = it }
        }
    }

    private fun hand() {
        val c = current ?: return
        current = null
        synchronized(lock) { ready.addLast(c); lock.notifyAll() }
    }

    private fun check() {
        // The same exception, so that the kind stays the same: a printer that is gone is not a broken document.
        when (val f = failure) { null -> {} ; is IOException, is RuntimeException, is Error -> throw f; else -> throw IOException(f) }
    }

    /** Waits until everything has been passed on. */
    override fun flush() {
        hand()
        synchronized(lock) {
            while (failure == null && (ready.isNotEmpty() || sending)) lock.wait()
            check()
        }
    }

    /** Drops what is still waiting, and waits for the piece that is being sent. Call [flush] first to keep it all. */
    override fun close() {
        synchronized(lock) { closed = true; ready.clear(); lock.notifyAll() }
        var interrupted = false
        while (thread.isAlive) try { thread.join() } catch (e: InterruptedException) { interrupted = true }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun pass() {
        while (true) {
            val b = synchronized(lock) {
                while (ready.isEmpty() && !closed) lock.wait()
                if (closed) return
                sending = true
                ready.removeFirst()
            }
            val f = try { send(b.bytes, b.used); null } catch (e: Throwable) { e }
            synchronized(lock) {
                sending = false
                b.used = 0; spare.addLast(b)
                if (f != null) { failure = f; ready.clear() }
                lock.notifyAll()
                if (f != null) return
            }
        }
    }

    private companion object { const val SIZE = 64 * 1024 }
}
